"""
YuCheng R11M Smart Ring - BLE Data Collector
Connects directly to the ring via Bluetooth LE, pulls all health data,
and stores it in PostgreSQL.

Protocol reverse-engineered from com.yucheng.ycbtsdk (v4.0.5)

Multi-chunk response pattern:
  - Send command: group=5, key=K (HEALTH history request)
  - Ring replies on key=K with metadata (count etc.)
  - Ring sends data chunks on key=K+15 (continuation key)
  - Ring sends terminator on key=0x80 with [chunkCount, ?, totalBytes_le16, crc_le16]
  - We accumulate all K+15 payloads, then parse using fixed-size record formats:
      Sport (key=2):  14 bytes/record
      Sleep (key=4):  variable (header + segments)
      Heart (key=6):  6 bytes/record
      Blood (key=8):  8 bytes/record
      All   (key=9):  20 bytes/record
"""

import asyncio
import struct
import time
import logging
import sys
from datetime import datetime, timezone
from typing import Optional

import psycopg2
from bleak import BleakClient, BleakScanner

# ---------------------------------------------------------------------------
# BLE UUIDs (from CMD.java)
# ---------------------------------------------------------------------------
SERVICE_UUID = "be940000-7333-be46-b7ae-689e71722bd5"
CHAR_WRITE = "be940001-7333-be46-b7ae-689e71722bd5"
CHAR_NOTIFY = "be940003-7333-be46-b7ae-689e71722bd5"

HR_MEASUREMENT = "00002a37-0000-1000-8000-00805f9b34fb"

# ---------------------------------------------------------------------------
# Protocol constants
# ---------------------------------------------------------------------------
GROUP_SETTING = 1
GROUP_GET = 2
GROUP_APPCONTROL = 3
GROUP_HEALTH = 5
GROUP_REAL = 6

GET_DEVICE_INFO = 0
GET_SUPPORT_FUNCTION = 1
GET_NOW_STEP = 12

APPCONTROL_REAL_DATA = 9

HEALTH_HISTORY_SPORT = 2
HEALTH_HISTORY_SLEEP = 4
HEALTH_HISTORY_HEART = 6
HEALTH_HISTORY_BLOOD = 8
HEALTH_HISTORY_ALL = 9
HEALTH_HISTORY_BLOOD_OXYGEN = 26
HEALTH_HISTORY_TEMP = 30

HEALTH_HISTORY_BLOCK = 128  # terminator key (0x80)

YC_EPOCH = 946684800  # Unix ts of 2000-01-01 00:00:00 UTC

# ---------------------------------------------------------------------------
# DB
# ---------------------------------------------------------------------------
from db import DB_CONFIG

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
    datefmt="%Y-%m-%d %H:%M:%S",
)
log = logging.getLogger("ring")


# ---------------------------------------------------------------------------
# CRC16 + packet builder
# ---------------------------------------------------------------------------
def crc16(data: bytes) -> int:
    crc = 0xFFFF
    for b in data:
        crc &= 0xFFFF
        crc = ((crc >> 8) & 0xFF) | ((crc << 8) & 0xFF00)
        crc ^= b & 0xFF
        crc ^= (crc & 0xFF) >> 4
        crc ^= (crc << 12) & 0xFFFF
        crc ^= ((crc & 0xFF) << 5) & 0xFFFF
    return crc & 0xFFFF


def build_packet(group: int, key: int, payload: bytes = b"") -> bytes:
    total_len = len(payload) + 6
    body = bytes([group, key, total_len & 0xFF, (total_len >> 8) & 0xFF]) + payload
    c = crc16(body)
    return body + bytes([c & 0xFF, (c >> 8) & 0xFF])


def parse_packet(data: bytes) -> Optional[dict]:
    if len(data) < 6:
        return None
    group = data[0] & 0xFF
    key = data[1] & 0xFF
    total_len = (data[2] & 0xFF) | ((data[3] & 0xFF) << 8)
    if total_len > len(data):
        return None
    payload = data[4:total_len - 2]
    return {"group": group, "key": key, "payload": payload, "raw": data[:total_len]}


def yc_ts(payload: bytes, off: int) -> datetime:
    raw = int.from_bytes(payload[off:off + 4], "little")
    return datetime.fromtimestamp(raw + YC_EPOCH, tz=timezone.utc)


# ---------------------------------------------------------------------------
# Record parsers (formats verified against decompiled DataUnpack.java case 2/6/8/9)
# ---------------------------------------------------------------------------
def parse_sport(payload: bytes) -> list[dict]:
    out = []
    i = 0
    while i + 14 <= len(payload):
        out.append({
            "start_time": yc_ts(payload, i),
            "end_time": yc_ts(payload, i + 4),
            "steps": int.from_bytes(payload[i + 8:i + 10], "little"),
            "calories": int.from_bytes(payload[i + 10:i + 12], "little"),
            "distance": int.from_bytes(payload[i + 12:i + 14], "little"),
        })
        i += 14
    return out


def parse_heart(payload: bytes) -> list[dict]:
    out = []
    i = 0
    while i + 6 <= len(payload):
        ts = yc_ts(payload, i)
        mode = payload[i + 4] & 0xFF
        hr = payload[i + 5] & 0xFF
        if hr > 0:
            out.append({"timestamp": ts, "heart_rate": hr, "mode": mode})
        i += 6
    return out


def parse_blood(payload: bytes) -> list[dict]:
    """key=8 records: only HR and mode are real measurements.
    SBP/DBP are user-anchored firmware estimates (no cuff hardware) and dropped."""
    out = []
    i = 0
    while i + 8 <= len(payload):
        ts = yc_ts(payload, i)
        is_inflated = payload[i + 4] & 0xFF
        hr = payload[i + 7] & 0xFF
        if hr > 0:
            out.append({
                "timestamp": ts,
                "mode": is_inflated,
                "heart_rate": hr,
            })
        i += 8
    return out


def parse_all(payload: bytes) -> list[dict]:
    """HistoryAll: 20-byte combined snapshot.
    SBP/DBP/body_fat/blood_sugar bytes are firmware fictions (no hardware basis)
    and dropped. Temperature bytes are typically zero in this stream -- the real
    skin-thermistor data lives in HEALTH_HISTORY_TEMP=30."""
    out = []
    i = 0
    while i + 20 <= len(payload):
        ts = yc_ts(payload, i)
        steps = int.from_bytes(payload[i + 4:i + 6], "little")
        hr = payload[i + 6] & 0xFF
        spo2 = payload[i + 9] & 0xFF
        resp = payload[i + 10] & 0xFF
        hrv = payload[i + 11] & 0xFF
        cvrr = payload[i + 12] & 0xFF
        temp_int = payload[i + 13] & 0xFF
        temp_frac = payload[i + 14] & 0xFF
        temperature = (temp_int + temp_frac / 10.0) if temp_int > 0 else None
        rec = {"timestamp": ts}
        if steps > 0:
            rec["steps"] = steps
        if hr > 0:
            rec["heart_rate"] = hr
        if spo2 > 0:
            rec["spo2"] = spo2
        if resp > 0:
            rec["respiratory_rate"] = resp
        if hrv > 0:
            rec["hrv"] = hrv
        if cvrr > 0:
            rec["cvrr"] = cvrr
        if temperature and temperature > 25:
            rec["temperature"] = temperature
        if len(rec) > 1:
            out.append(rec)
        i += 20
    return out


def parse_temperature(payload: bytes) -> list[dict]:
    """key=30 records: 7 bytes per record.
    Layout per DataUnpack.java case 30: [ts_4][type_1][temp_int_1][temp_frac_1]
    Skin thermistor reading; absolute value not core temp -- useful for deltas."""
    out = []
    i = 0
    while i + 7 <= len(payload):
        ts = yc_ts(payload, i)
        mode = payload[i + 4] & 0xFF
        temp_int = payload[i + 5] & 0xFF
        temp_frac = payload[i + 6] & 0xFF
        if temp_int > 0:
            temperature = temp_int + temp_frac / 10.0
            if 25.0 < temperature < 45.0:  # plausible skin-temp window
                out.append({
                    "timestamp": ts,
                    "temperature_c": temperature,
                    "mode": mode,
                })
        i += 7
    return out


def parse_sleep(payload: bytes) -> list[dict]:
    """HistorySleep: payload contains one or more sleep blocks.
    Each block (matches DataUnpack.java case 4):
      bytes 0-1: ignored
      bytes 2-3: blockLen (LE16) - total bytes for this block including header
      bytes 4-7: startTime (LE32, YC epoch)
      bytes 8-11: endTime (LE32)
      bytes 12-13: deepSleepCount or lightSleepCount (depends on bytes14-15 marker)
      bytes 14-15: 0xFFFF -> remTotal mode; else lightSleepCount
      bytes 16-19: deepTotal/lightTotal/remTotal (varies by mode)
      bytes 20..(blockLen-1): 8-byte segments [type][ts4][duration3]
    Multiplier: when bytes14-15 != 0xFFFF, deep/light totals stored in MINUTES (multiplied by 60 in SDK)."""
    out = []
    pos = 0
    n = len(payload)
    while pos + 20 <= n:
        block_len = (payload[pos + 2] & 0xFF) | ((payload[pos + 3] & 0xFF) << 8)
        if block_len < 20 or pos + block_len > n:
            break
        start = yc_ts(payload, pos + 4)
        end = yc_ts(payload, pos + 8)

        deep_count = (payload[pos + 12] & 0xFF) | ((payload[pos + 13] & 0xFF) << 8)
        marker = (payload[pos + 14] & 0xFF) | ((payload[pos + 15] & 0xFF) << 8)
        v1 = (payload[pos + 16] & 0xFF) | ((payload[pos + 17] & 0xFF) << 8)
        v2 = (payload[pos + 18] & 0xFF) | ((payload[pos + 19] & 0xFF) << 8)
        if marker == 0xFFFF:
            light_count = 0
            rem_total = v1
            wake_minutes = v2
            deep_total_min = 0
            light_total_min = 0
        else:
            light_count = marker
            rem_total = 0
            deep_total_min = v1
            light_total_min = v2
            wake_minutes = 0

        segments = []
        wake_count = 0
        wake_duration = 0
        seen_segs = set()
        i = pos + 20
        block_end = pos + block_len
        while i + 8 <= block_end:
            stype = payload[i] & 0xFF
            seg_start = yc_ts(payload, i + 1)
            seg_len = int.from_bytes(payload[i + 5:i + 8], "little")
            type_name = {0xF1: "deep", 0xF2: "light", 0xF3: "rem",
                         0xF4: "awake", 0xF5: "nap"}.get(stype, f"unknown_{stype:02x}")
            key = (seg_start, type_name)
            if key not in seen_segs:
                seen_segs.add(key)
                segments.append({
                    "type": type_name,
                    "start_time": seg_start,
                    "duration_sec": seg_len,
                })
                if stype == 0xF4:
                    wake_count += 1
                    wake_duration += seg_len
            i += 8

        # Compute totals from segments (header totals are unreliable across
        # firmware variants); fall back to header values if no segments parsed.
        seg_totals = {"deep": 0, "light": 0, "rem": 0, "awake": 0}
        for s in segments:
            if s["type"] in seg_totals:
                seg_totals[s["type"]] += s["duration_sec"]
        out.append({
            "start_time": start,
            "end_time": end,
            "deep_sleep_sec": seg_totals["deep"] or deep_total_min * 60,
            "light_sleep_sec": seg_totals["light"] or light_total_min * 60,
            "rem_sleep_sec": seg_totals["rem"] or rem_total,
            "wake_count": wake_count,
            "wake_duration_sec": seg_totals["awake"] or wake_minutes * 60,
            "segments": segments,
        })
        pos += block_len
    return out


def parse_realtime_all(payload: bytes) -> dict:
    """unpackGetAllRealDataFromDevice (>=21 bytes)."""
    if len(payload) < 21:
        return {}
    # bytes [1] sbp and [2] dbp intentionally skipped: firmware fictions (no cuff)
    hr = payload[0] & 0xFF
    spo2 = payload[3] & 0xFF
    resp = payload[4] & 0xFF
    temp_int = payload[5] & 0xFF
    temp_frac = payload[6] & 0xFF
    real_steps = payload[7] | (payload[8] << 8) | (payload[9] << 16)
    real_cal = payload[10] | (payload[11] << 8)
    real_dist = payload[12] | (payload[13] << 8)
    sports_steps = payload[14] | (payload[15] << 8) | (payload[16] << 16)
    sports_cal = payload[17] | (payload[18] << 8)
    sports_dist = payload[19] | (payload[20] << 8)
    temperature = (temp_int + temp_frac / 10.0) if temp_int > 0 else None
    return {
        "timestamp": datetime.now(timezone.utc),
        "heart_rate": hr,
        "spo2": spo2,
        "respiratory_rate": resp,
        "temperature": temperature,
        "steps": real_steps,
        "calories": real_cal,
        "distance": real_dist,
        "sports_steps": sports_steps,
        "sports_calories": sports_cal,
        "sports_distance": sports_dist,
    }


# ---------------------------------------------------------------------------
# Database
# ---------------------------------------------------------------------------
def get_db():
    return psycopg2.connect(**DB_CONFIG)


def init_db():
    conn = get_db()
    cur = conn.cursor()
    cur.execute("CREATE SCHEMA IF NOT EXISTS ring;")
    cur.execute("""
    CREATE TABLE IF NOT EXISTS ring.device_info (
        id SERIAL PRIMARY KEY,
        mac_address TEXT UNIQUE NOT NULL,
        device_name TEXT,
        firmware_version TEXT,
        first_seen TIMESTAMPTZ DEFAULT NOW(),
        last_sync TIMESTAMPTZ
    );""")
    cur.execute("""
    CREATE TABLE IF NOT EXISTS ring.sport (
        id SERIAL PRIMARY KEY,
        mac_address TEXT NOT NULL,
        start_time TIMESTAMPTZ NOT NULL,
        end_time TIMESTAMPTZ NOT NULL,
        steps INT, calories INT, distance INT,
        synced_at TIMESTAMPTZ DEFAULT NOW(),
        UNIQUE(mac_address, start_time)
    );""")
    cur.execute("""
    CREATE TABLE IF NOT EXISTS ring.sleep_summary (
        id SERIAL PRIMARY KEY,
        mac_address TEXT NOT NULL,
        start_time TIMESTAMPTZ NOT NULL,
        end_time TIMESTAMPTZ NOT NULL,
        deep_sleep_sec INT, light_sleep_sec INT, rem_sleep_sec INT,
        wake_count INT, wake_duration_sec INT,
        synced_at TIMESTAMPTZ DEFAULT NOW(),
        UNIQUE(mac_address, start_time)
    );""")
    cur.execute("""
    CREATE TABLE IF NOT EXISTS ring.sleep_segments (
        id SERIAL PRIMARY KEY,
        mac_address TEXT NOT NULL,
        sleep_summary_start TIMESTAMPTZ NOT NULL,
        segment_type TEXT NOT NULL,
        start_time TIMESTAMPTZ NOT NULL,
        duration_sec INT,
        UNIQUE(mac_address, start_time, segment_type)
    );""")
    cur.execute("""
    CREATE TABLE IF NOT EXISTS ring.heart_rate (
        id SERIAL PRIMARY KEY,
        mac_address TEXT NOT NULL,
        timestamp TIMESTAMPTZ NOT NULL,
        heart_rate INT NOT NULL,
        mode INT,
        synced_at TIMESTAMPTZ DEFAULT NOW(),
        UNIQUE(mac_address, timestamp)
    );""")
    cur.execute("""
    CREATE TABLE IF NOT EXISTS ring.blood_pressure (
        id SERIAL PRIMARY KEY,
        mac_address TEXT NOT NULL,
        timestamp TIMESTAMPTZ NOT NULL,
        mode INT, heart_rate INT,
        synced_at TIMESTAMPTZ DEFAULT NOW(),
        UNIQUE(mac_address, timestamp)
    );""")
    cur.execute("""
    CREATE TABLE IF NOT EXISTS ring.combined_health (
        id SERIAL PRIMARY KEY,
        mac_address TEXT NOT NULL,
        timestamp TIMESTAMPTZ NOT NULL,
        steps INT, heart_rate INT,
        spo2 INT, respiratory_rate INT, hrv INT, cvrr INT,
        temperature REAL,
        synced_at TIMESTAMPTZ DEFAULT NOW(),
        UNIQUE(mac_address, timestamp)
    );""")
    cur.execute("""
    CREATE TABLE IF NOT EXISTS ring.realtime_snapshot (
        id SERIAL PRIMARY KEY,
        mac_address TEXT NOT NULL,
        timestamp TIMESTAMPTZ NOT NULL,
        heart_rate INT,
        spo2 INT, respiratory_rate INT, temperature REAL,
        steps INT, calories INT, distance INT,
        sports_steps INT, sports_calories INT, sports_distance INT
    );""")
    cur.execute("""
    CREATE TABLE IF NOT EXISTS ring.temperature (
        id SERIAL PRIMARY KEY,
        mac_address TEXT NOT NULL,
        timestamp TIMESTAMPTZ NOT NULL,
        temperature_c REAL NOT NULL,
        mode INT,
        synced_at TIMESTAMPTZ DEFAULT NOW(),
        UNIQUE(mac_address, timestamp)
    );""")
    cur.execute("""
    CREATE TABLE IF NOT EXISTS ring.hr_stream (
        id SERIAL PRIMARY KEY,
        mac_address TEXT NOT NULL,
        timestamp TIMESTAMPTZ NOT NULL,
        heart_rate INT NOT NULL
    );""")

    # Idempotent column additions for tables created by earlier versions.
    # Fictional fields (sbp/dbp/body_fat/blood_sugar/uric_acid/blood_lipids) are
    # NOT added back -- they were dropped on 2026-05-05 because no hardware
    # on the ring (PPG + accel + thermistor) can physically measure them.
    for stmt in [
        "ALTER TABLE ring.heart_rate ADD COLUMN IF NOT EXISTS mode INT",
        "ALTER TABLE ring.blood_pressure ADD COLUMN IF NOT EXISTS heart_rate INT",
        "ALTER TABLE ring.combined_health ADD COLUMN IF NOT EXISTS steps INT",
        "ALTER TABLE ring.combined_health ADD COLUMN IF NOT EXISTS cvrr INT",
        "ALTER TABLE ring.realtime_snapshot ADD COLUMN IF NOT EXISTS sports_steps INT",
        "ALTER TABLE ring.realtime_snapshot ADD COLUMN IF NOT EXISTS sports_calories INT",
        "ALTER TABLE ring.realtime_snapshot ADD COLUMN IF NOT EXISTS sports_distance INT",
    ]:
        cur.execute(stmt)

    conn.commit()
    cur.close()
    conn.close()
    log.info("DB schema initialized")


def save_sport(conn, mac, recs):
    cur = conn.cursor()
    for r in recs:
        cur.execute("""INSERT INTO ring.sport
            (mac_address, start_time, end_time, steps, calories, distance)
            VALUES (%s,%s,%s,%s,%s,%s)
            ON CONFLICT (mac_address, start_time) DO NOTHING""",
            (mac, r["start_time"], r["end_time"], r["steps"], r["calories"], r["distance"]))
    conn.commit()
    cur.close()
    log.info(f"  saved {len(recs)} sport records")


def save_heart(conn, mac, recs):
    cur = conn.cursor()
    for r in recs:
        cur.execute("""INSERT INTO ring.heart_rate
            (mac_address, timestamp, heart_rate, mode)
            VALUES (%s,%s,%s,%s)
            ON CONFLICT (mac_address, timestamp) DO NOTHING""",
            (mac, r["timestamp"], r["heart_rate"], r.get("mode", 0)))
    conn.commit()
    cur.close()
    log.info(f"  saved {len(recs)} heart records")


def save_blood(conn, mac, recs):
    cur = conn.cursor()
    for r in recs:
        cur.execute("""INSERT INTO ring.blood_pressure
            (mac_address, timestamp, mode, heart_rate)
            VALUES (%s,%s,%s,%s)
            ON CONFLICT (mac_address, timestamp) DO NOTHING""",
            (mac, r["timestamp"], r["mode"], r.get("heart_rate")))
    conn.commit()
    cur.close()
    log.info(f"  saved {len(recs)} blood pressure records")


def save_combined(conn, mac, recs):
    cur = conn.cursor()
    for r in recs:
        cur.execute("""INSERT INTO ring.combined_health
            (mac_address, timestamp, steps, heart_rate,
             spo2, respiratory_rate, hrv, cvrr, temperature)
            VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s)
            ON CONFLICT (mac_address, timestamp) DO NOTHING""",
            (mac, r["timestamp"], r.get("steps"), r.get("heart_rate"),
             r.get("spo2"), r.get("respiratory_rate"),
             r.get("hrv"), r.get("cvrr"), r.get("temperature")))
    conn.commit()
    cur.close()
    log.info(f"  saved {len(recs)} combined records")


def save_temperature(conn, mac, recs):
    cur = conn.cursor()
    for r in recs:
        cur.execute("""INSERT INTO ring.temperature
            (mac_address, timestamp, temperature_c, mode)
            VALUES (%s,%s,%s,%s)
            ON CONFLICT (mac_address, timestamp) DO NOTHING""",
            (mac, r["timestamp"], r["temperature_c"], r.get("mode", 0)))
    conn.commit()
    cur.close()
    log.info(f"  saved {len(recs)} temperature records")


def save_sleep(conn, mac, recs):
    cur = conn.cursor()
    for r in recs:
        cur.execute("""INSERT INTO ring.sleep_summary
            (mac_address, start_time, end_time, deep_sleep_sec, light_sleep_sec,
             rem_sleep_sec, wake_count, wake_duration_sec)
            VALUES (%s,%s,%s,%s,%s,%s,%s,%s)
            ON CONFLICT (mac_address, start_time) DO NOTHING""",
            (mac, r["start_time"], r["end_time"], r["deep_sleep_sec"],
             r["light_sleep_sec"], r["rem_sleep_sec"], r["wake_count"],
             r["wake_duration_sec"]))
        for seg in r.get("segments", []):
            cur.execute("""INSERT INTO ring.sleep_segments
                (mac_address, sleep_summary_start, segment_type, start_time, duration_sec)
                VALUES (%s,%s,%s,%s,%s)
                ON CONFLICT (mac_address, start_time, segment_type) DO NOTHING""",
                (mac, r["start_time"], seg["type"], seg["start_time"], seg["duration_sec"]))
    conn.commit()
    cur.close()
    log.info(f"  saved {len(recs)} sleep records")


def save_realtime(conn, mac, data):
    if not data:
        return
    cur = conn.cursor()
    cur.execute("""INSERT INTO ring.realtime_snapshot
        (mac_address, timestamp, heart_rate, spo2,
         respiratory_rate, temperature, steps, calories, distance,
         sports_steps, sports_calories, sports_distance)
        VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)""",
        (mac, data["timestamp"], data.get("heart_rate"),
         data.get("spo2"), data.get("respiratory_rate"),
         data.get("temperature"), data.get("steps"), data.get("calories"),
         data.get("distance"), data.get("sports_steps"),
         data.get("sports_calories"), data.get("sports_distance")))
    conn.commit()
    cur.close()


# ---------------------------------------------------------------------------
# BLE Ring Client
# ---------------------------------------------------------------------------
class RingCollector:
    def __init__(self, mac_address: str):
        self.mac = mac_address
        self.client: Optional[BleakClient] = None

        # Per-packet reassembly buffer (for large fragmented packets)
        self._frag_buf = bytearray()
        self._frag_expected = 0

        # Queue of complete packets seen since last command
        self._packets: list[dict] = []
        self._new_packet_event = asyncio.Event()

    def _on_notify(self, sender, data: bytearray):
        """Defragment BLE notifications into ring protocol packets."""
        if len(self._frag_buf) == 0:
            if len(data) < 4:
                return
            self._frag_expected = (data[2] & 0xFF) | ((data[3] & 0xFF) << 8)
        self._frag_buf.extend(data)

        if 0 < self._frag_expected <= len(self._frag_buf):
            pkt = parse_packet(bytes(self._frag_buf[:self._frag_expected]))
            self._frag_buf = bytearray()
            self._frag_expected = 0
            if pkt:
                log.debug(f"  pkt g={pkt['group']:02x} k={pkt['key']:02x} len={len(pkt['payload'])}")
                self._packets.append(pkt)
                self._new_packet_event.set()

    def _on_hr_notify(self, sender, data: bytearray):
        if len(data) < 2:
            return
        flags = data[0]
        hr = int.from_bytes(data[1:3], "little") if (flags & 0x01) else data[1]
        log.info(f"  HR (BLE-std): {hr} bpm")
        try:
            conn = get_db()
            cur = conn.cursor()
            cur.execute("INSERT INTO ring.hr_stream (mac_address, timestamp, heart_rate) VALUES (%s, NOW(), %s)",
                        (self.mac, hr))
            conn.commit()
            cur.close()
            conn.close()
        except Exception:
            pass

    async def connect(self):
        log.info(f"Connecting to {self.mac}...")
        self.client = BleakClient(self.mac, timeout=30.0)
        await self.client.connect()
        log.info(f"Connected. MTU={self.client.mtu_size}")

        await self.client.start_notify(CHAR_WRITE, self._on_notify)
        log.info("Subscribed: be940001 (indicate)")
        try:
            await self.client.start_notify(CHAR_NOTIFY, self._on_notify)
            log.info("Subscribed: be940003 (notify)")
        except Exception as e:
            log.warning(f"be940003: {e}")
        try:
            await self.client.start_notify(HR_MEASUREMENT, self._on_hr_notify)
            log.info("Subscribed: standard HR 0x2A37")
        except Exception as e:
            log.debug(f"HR std: {e}")

    async def disconnect(self):
        if self.client and self.client.is_connected:
            await self.client.disconnect()
            log.info("Disconnected")

    async def send_raw(self, group: int, key: int, payload: bytes = b""):
        pkt = build_packet(group, key, payload)
        log.info(f"  >> g={group:02x} k={key:02x} [{len(pkt)}] {pkt.hex()}")
        await self.client.write_gatt_char(CHAR_WRITE, pkt, response=False)

    async def send_simple(self, group: int, key: int, payload: bytes = b"",
                          timeout: float = 3.0) -> Optional[dict]:
        """Send and wait for a single response packet matching (group, key)."""
        self._packets.clear()
        self._new_packet_event.clear()
        await self.send_raw(group, key, payload)

        deadline = asyncio.get_event_loop().time() + timeout
        while True:
            try:
                remaining = deadline - asyncio.get_event_loop().time()
                if remaining <= 0:
                    return None
                await asyncio.wait_for(self._new_packet_event.wait(), timeout=remaining)
            except asyncio.TimeoutError:
                return None
            self._new_packet_event.clear()
            for p in list(self._packets):
                if p["group"] == group and p["key"] == key:
                    return p

    async def request_history(self, key: int, idle_timeout: float = 8.0,
                              hard_timeout: float = 600.0) -> bytes:
        """Send a HEALTH history request and accumulate continuation chunks
        (key+15) until the terminator (key=0x80) arrives or idle timeout passes."""
        self._packets.clear()
        self._new_packet_event.clear()
        await self.send_raw(GROUP_HEALTH, key)

        chunk_key = key + 15
        chunks = bytearray()
        terminator = None
        deadline = asyncio.get_event_loop().time() + hard_timeout
        last_packet_time = asyncio.get_event_loop().time()

        while True:
            now = asyncio.get_event_loop().time()
            if now > deadline:
                log.warning(f"  hard timeout waiting for key={key}")
                break
            if now - last_packet_time > idle_timeout:
                log.debug(f"  idle timeout, assuming complete for key={key}")
                break
            try:
                await asyncio.wait_for(self._new_packet_event.wait(),
                                       timeout=min(idle_timeout, deadline - now))
            except asyncio.TimeoutError:
                continue
            self._new_packet_event.clear()
            while self._packets:
                p = self._packets.pop(0)
                last_packet_time = asyncio.get_event_loop().time()
                if p["group"] != GROUP_HEALTH:
                    continue
                if p["key"] == chunk_key:
                    chunks.extend(p["payload"])
                elif p["key"] == HEALTH_HISTORY_BLOCK:
                    terminator = p["payload"]
                elif p["key"] == key:
                    log.info(f"  meta for key={key}: {p['payload'].hex()}")
            if terminator is not None:
                break

        if terminator and len(terminator) >= 4:
            chunk_count = terminator[0]
            total_bytes = (terminator[2] & 0xFF) | ((terminator[3] & 0xFF) << 8)
            log.info(f"  key={key}: terminator chunks={chunk_count} bytes={total_bytes} (got {len(chunks)})")

        return bytes(chunks)

    async def sync_history(self, key: int, parser, saver, db_conn):
        log.info(f"=== Sync history key={key} ===")
        data = await self.request_history(key)
        if not data:
            log.info(f"  no data for key={key}")
            return
        recs = parser(data)
        if recs:
            saver(db_conn, self.mac, recs)
        else:
            log.info(f"  parsed 0 records from {len(data)} bytes")

    async def sync_all_history(self):
        conn = get_db()
        try:
            # Order: small/fast streams first, large slow ones last. If the BLE
            # connection drops mid-sync, we lose less data this way.
            await self.sync_history(HEALTH_HISTORY_HEART, parse_heart, save_heart, conn)
            await self.sync_history(HEALTH_HISTORY_TEMP, parse_temperature, save_temperature, conn)
            await self.sync_history(HEALTH_HISTORY_SPORT, parse_sport, save_sport, conn)
            await self.sync_history(HEALTH_HISTORY_BLOOD, parse_blood, save_blood, conn)
            await self.sync_history(HEALTH_HISTORY_ALL, parse_all, save_combined, conn)
            await self.sync_history(HEALTH_HISTORY_SLEEP, parse_sleep, save_sleep, conn)

            cur = conn.cursor()
            cur.execute("""INSERT INTO ring.device_info (mac_address, last_sync)
                VALUES (%s, NOW())
                ON CONFLICT (mac_address) DO UPDATE SET last_sync = NOW()""",
                (self.mac,))
            conn.commit()
            cur.close()
        finally:
            conn.close()

    async def get_device_info(self) -> Optional[dict]:
        resp = await self.send_simple(GROUP_GET, GET_DEVICE_INFO, bytes([0x47, 0x43]))
        if resp:
            log.info(f"  device_info payload: {resp['payload'].hex()}")
        return resp

    async def set_time(self):
        # IMPORTANT: send UTC, not local time. The ring's "seconds since 2000"
        # timestamp counter is treated as UTC by yc_ts() / DataUnpack. If we set
        # it from naive local time, every history record comes back offset by
        # the local UTC delta. Pre-2026-05-05 data was logged this way and
        # required a one-shot +offset migration on the DB.
        now = datetime.now(timezone.utc)
        payload = bytes([
            now.year & 0xFF, (now.year >> 8) & 0xFF,
            now.month, now.day, now.hour, now.minute, now.second,
            now.weekday(),
        ])
        await self.send_simple(GROUP_SETTING, 0, payload)

    async def enable_temperature_monitor(self, interval_min: int = 30):
        """Tell the ring to record skin temperature every interval_min minutes.
        Without this the HEALTH_HISTORY_TEMP=30 stream returns empty.
        Cmd 288 = group=1 key=32, payload=[enabled, interval_minutes].
        See YCBTClient.settingTemperatureMonitor."""
        payload = bytes([1, interval_min & 0xFF])
        await self.send_simple(GROUP_SETTING, 32, payload)

    async def set_broadcast_interval(self, interval_ms: int = 1000):
        """Set BLE advertising interval in ms. Lower = faster discovery,
        higher = longer battery. Default firmware is ~5000ms which makes
        scheduled sync scans flaky. 1000ms (1s) is a reasonable balance.
        Cmd 300 = group=1 key=44, payload=[lo, hi] (uint16 little-endian)."""
        payload = bytes([interval_ms & 0xFF, (interval_ms >> 8) & 0xFF])
        await self.send_simple(GROUP_SETTING, 44, payload)

    async def get_now_step(self) -> Optional[dict]:
        resp = await self.send_simple(GROUP_GET, GET_NOW_STEP)
        if resp and len(resp["payload"]) >= 14:
            p = resp["payload"]
            steps = p[0] | (p[1] << 8) | (p[2] << 16)
            cal = p[3] | (p[4] << 8)
            dist = p[5] | (p[6] << 8)
            log.info(f"  Now: steps={steps} cal={cal} dist={dist}")
            return {"steps": steps, "calories": cal, "distance": dist}
        return None


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------
async def scan_for_ring(name_prefix="R11M", timeout=10.0) -> Optional[str]:
    log.info(f"Scanning for {name_prefix}...")
    devices = await BleakScanner.discover(timeout=timeout)
    for d in devices:
        if d.name and name_prefix in d.name:
            log.info(f"Found: {d.name} [{d.address}]")
            return d.address
    log.warning("Ring not found via scan")
    return None


async def run_sync(mac: str):
    collector = RingCollector(mac)
    try:
        await collector.connect()
        await asyncio.sleep(1)

        await collector.get_device_info()
        await collector.set_time()
        # idempotent device-side configuration -- safe to send every sync
        try:
            await collector.enable_temperature_monitor(interval_min=30)
        except Exception as e:
            log.warning(f"  enable_temperature_monitor failed: {e}")
        try:
            await collector.set_broadcast_interval(interval_ms=1000)
        except Exception as e:
            log.warning(f"  set_broadcast_interval failed: {e}")
        await collector.get_now_step()

        await collector.sync_all_history()

    except Exception as e:
        log.error(f"Sync error: {e}", exc_info=True)
    finally:
        await collector.disconnect()


async def main():
    log.info("Initializing DB...")
    init_db()

    mac = sys.argv[1] if len(sys.argv) > 1 and not sys.argv[1].startswith("--") else None
    if not mac:
        mac = await scan_for_ring()
    if not mac:
        # Fallback to known address from CLAUDE.md
        mac = "07:35:00:01:F7:26"
        log.info(f"Using known MAC {mac}")

    if "--loop" in sys.argv:
        interval = 300
        for arg in sys.argv:
            if arg.startswith("--interval="):
                interval = int(arg.split("=")[1])
        log.info(f"Loop mode: every {interval}s")
        while True:
            try:
                await run_sync(mac)
            except Exception as e:
                log.error(f"Sync failed: {e}")
            log.info(f"Sleeping {interval}s...")
            await asyncio.sleep(interval)
    else:
        await run_sync(mac)


if __name__ == "__main__":
    asyncio.run(main())
