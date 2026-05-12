#!/usr/bin/env python3
"""Seed ring.* tables in a dev database with realistic synthetic data.

Reproducible (seed=42). Generates 21 days of data for one fake MAC, with
hand-crafted edge cases:
  - 3-day gap centered 4 days ago (mimics YuCheng-app-erases-buffer pattern)
  - outlier short sleep night (10 days ago, ~3h)
  - outlier long sleep night (15 days ago, ~10.5h)
  - HRV crash day (7 days ago, RMSSD ~18ms vs baseline ~45ms)
  - SpO2 dip episode (2 days ago, several 90-93% readings overnight)

SAFETY: refuses to run unless the configured database name contains '_dev'.

Usage:
  RING_DB_NAME=my_app_dev_db python dev/seed_dev_db.py [--reset]
"""
import argparse
import random
import sys
from datetime import datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

# Allow `from db import DB_CONFIG` regardless of CWD
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from db import DB_CONFIG  # noqa: E402
import psycopg2  # noqa: E402
from psycopg2.extras import execute_values  # noqa: E402


SEED = 42
DEV_MAC = "DE:V0:00:00:00:01"
DEV_DEVICE_NAME = "DEV Fake Ring (seed)"
LOCAL_TZ = ZoneInfo("America/New_York")
DAYS = 21
GAP_DAYS_AGO = (3, 4, 5)      # 3-day data gap
SHORT_SLEEP_AGO = 10
LONG_SLEEP_AGO = 15
HRV_CRASH_AGO = 7
SPO2_DIP_AGO = 2


def assert_dev_db() -> None:
    name = DB_CONFIG["dbname"]
    if "_dev" not in name:
        sys.exit(f"SAFETY: refusing to seed into {name!r}; name must contain '_dev'.")


def reset_dev_mac(cur) -> None:
    tables = [
        "sleep_segments", "sleep_summary",
        "heart_rate", "combined_health", "temperature",
        "blood_pressure", "sport", "hr_stream",
        "realtime_snapshot", "device_info",
    ]
    for t in tables:
        cur.execute(f"DELETE FROM ring.{t} WHERE mac_address = %s", (DEV_MAC,))


def insert_device_info(cur) -> None:
    cur.execute(
        """INSERT INTO ring.device_info (mac_address, device_name, last_sync)
           VALUES (%s, %s, NOW())
           ON CONFLICT (mac_address) DO UPDATE SET last_sync = NOW()""",
        (DEV_MAC, DEV_DEVICE_NAME),
    )


def build_sleep_rows(rng: random.Random) -> tuple[list, list]:
    now = datetime.now(LOCAL_TZ)
    today = now.replace(hour=0, minute=0, second=0, microsecond=0)
    summaries: list = []
    segments: list = []

    for days_ago in range(DAYS, 0, -1):
        if days_ago in GAP_DAYS_AGO:
            continue
        day = today - timedelta(days=days_ago)

        if days_ago == SHORT_SLEEP_AGO:
            bed_offset_hours = 26 + rng.random()
            sleep_hours = 3.0
        elif days_ago == LONG_SLEEP_AGO:
            bed_offset_hours = 22.5
            sleep_hours = 10.5
        else:
            bed_offset_hours = 23 + (rng.random() - 0.5) * 2
            sleep_hours = 6.5 + rng.random() * 1.5

        start_time = day - timedelta(days=1) + timedelta(hours=bed_offset_hours)
        end_time = start_time + timedelta(hours=sleep_hours)

        total_sec = int(sleep_hours * 3600)
        deep = int(total_sec * (0.15 + 0.05 * rng.random()))
        rem = int(total_sec * (0.20 + 0.05 * rng.random()))
        wake_dur = 300
        light = total_sec - deep - rem - wake_dur
        wake_count = rng.randint(1, 3)

        summaries.append(
            (DEV_MAC, start_time, end_time, deep, light, rem, wake_count, wake_dur)
        )

        t = start_time
        for seg_type, dur in [
            ("light", light // 2),
            ("deep", deep),
            ("light", light - light // 2),
            ("awake", wake_dur),
            ("rem", rem),
        ]:
            segments.append((DEV_MAC, start_time, seg_type, t, dur))
            t += timedelta(seconds=dur)

    return summaries, segments


def build_heart_rate_rows(rng: random.Random) -> list:
    now = datetime.now(LOCAL_TZ)
    start = now.replace(hour=0, minute=0, second=0, microsecond=0) - timedelta(days=DAYS)
    rows: list = []
    t = start
    while t < now:
        days_ago = (now - t).days
        if days_ago in GAP_DAYS_AGO:
            t += timedelta(minutes=15)
            continue
        hour = t.hour
        if 0 <= hour < 6 or 22 <= hour < 24:
            base = 55
        elif 6 <= hour < 9:
            base = 62
        elif 14 <= hour < 16:
            base = 70
        else:
            base = 65
        hr = max(40, min(180, base + int(rng.gauss(0, 4))))
        rows.append((DEV_MAC, t, hr, 0))
        t += timedelta(minutes=15)
    return rows


def build_combined_health_rows(rng: random.Random) -> list:
    now = datetime.now(LOCAL_TZ)
    start = now.replace(hour=0, minute=0, second=0, microsecond=0) - timedelta(days=DAYS)
    rows: list = []
    t = start
    while t < now:
        days_ago = (now - t).days
        if days_ago in GAP_DAYS_AGO:
            t += timedelta(hours=1)
            continue
        hrv_base = 18 if days_ago == HRV_CRASH_AGO else 45
        hrv = max(10, int(rng.gauss(hrv_base, 6)))
        spo2_base = 92 if (days_ago == SPO2_DIP_AGO and 1 <= t.hour <= 4) else 97
        spo2 = max(85, min(100, int(rng.gauss(spo2_base, 1))))
        hr = max(40, min(180, 62 + int(rng.gauss(0, 5))))
        rr = max(10, int(rng.gauss(16, 2)))
        cvrr = max(20, int(rng.gauss(50, 10)))
        temperature = round(rng.gauss(36.5, 0.2), 2)
        steps = rng.randint(0, 200) if 7 <= t.hour <= 22 else 0
        rows.append((DEV_MAC, t, steps, hr, spo2, rr, hrv, cvrr, temperature))
        t += timedelta(hours=1)
    return rows


def build_temperature_rows(rng: random.Random) -> list:
    now = datetime.now(LOCAL_TZ)
    start = now.replace(hour=0, minute=0, second=0, microsecond=0) - timedelta(days=DAYS)
    rows: list = []
    t = start
    while t < now:
        days_ago = (now - t).days
        if days_ago in GAP_DAYS_AGO:
            t += timedelta(hours=1)
            continue
        temp_c = round(rng.gauss(36.3, 0.3), 2)
        rows.append((DEV_MAC, t, temp_c, 0))
        t += timedelta(hours=1)
    return rows


def bulk_insert(cur, sql: str, rows: list) -> int:
    if not rows:
        return 0
    execute_values(cur, sql, rows, page_size=500)
    return len(rows)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reset", action="store_true",
                        help="Delete existing rows for the dev MAC before inserting")
    args = parser.parse_args()

    assert_dev_db()
    print(f"Seeding {DB_CONFIG['dbname']!r} for MAC {DEV_MAC} "
          f"({DAYS} days, seed={SEED})...", flush=True)

    rng = random.Random(SEED)
    conn = psycopg2.connect(**DB_CONFIG)
    try:
        cur = conn.cursor()
        if args.reset:
            print("  --reset: clearing prior rows for dev MAC", flush=True)
            reset_dev_mac(cur)
        insert_device_info(cur)

        summaries, segments = build_sleep_rows(rng)
        hr_rows = build_heart_rate_rows(rng)
        ch_rows = build_combined_health_rows(rng)
        tp_rows = build_temperature_rows(rng)
        print(f"  built rows: sleep={len(summaries)} segments={len(segments)} "
              f"hr={len(hr_rows)} combined={len(ch_rows)} temp={len(tp_rows)}", flush=True)

        ss = bulk_insert(cur,
            """INSERT INTO ring.sleep_summary
                (mac_address, start_time, end_time, deep_sleep_sec, light_sleep_sec,
                 rem_sleep_sec, wake_count, wake_duration_sec) VALUES %s
                ON CONFLICT (mac_address, start_time) DO NOTHING""",
            summaries)
        seg = bulk_insert(cur,
            """INSERT INTO ring.sleep_segments
                (mac_address, sleep_summary_start, segment_type, start_time, duration_sec) VALUES %s
                ON CONFLICT (mac_address, start_time, segment_type) DO NOTHING""",
            segments)
        hr = bulk_insert(cur,
            """INSERT INTO ring.heart_rate (mac_address, timestamp, heart_rate, mode) VALUES %s
                ON CONFLICT (mac_address, timestamp) DO NOTHING""",
            hr_rows)
        ch = bulk_insert(cur,
            """INSERT INTO ring.combined_health
                (mac_address, timestamp, steps, heart_rate, spo2, respiratory_rate,
                 hrv, cvrr, temperature) VALUES %s
                ON CONFLICT (mac_address, timestamp) DO NOTHING""",
            ch_rows)
        tp = bulk_insert(cur,
            """INSERT INTO ring.temperature (mac_address, timestamp, temperature_c, mode) VALUES %s
                ON CONFLICT (mac_address, timestamp) DO NOTHING""",
            tp_rows)

        conn.commit()
        print(f"Inserted: sleep_summary={ss}, sleep_segments={seg}, "
              f"heart_rate={hr}, combined_health={ch}, temperature={tp}", flush=True)
        print(f"Edge cases: gap days_ago={GAP_DAYS_AGO}, short sleep={SHORT_SLEEP_AGO}, "
              f"long sleep={LONG_SLEEP_AGO}, HRV crash={HRV_CRASH_AGO}, "
              f"SpO2 dip={SPO2_DIP_AGO}", flush=True)
    finally:
        conn.close()


if __name__ == "__main__":
    main()
