"""
Dump real ring history from Postgres -> JSONL trace fixture.

Reads recent rows from `ring.{heart_rate, sleep_summary, sleep_segments,
combined_health, temperature, sport}` for one MAC over a day-window, and
emits one JSON line per row in the format that RecordedBleSource (in the
Android app) consumes. The resulting trace makes the emulator look like a
real ring is connected.

Usage:
    python dev/dump_trace.py --mac 07:35:00:03:8C:FB --days 14 \
        -o android/app/src/main/assets/traces/realistic.jsonl

The output trace has the same shape as `sample_hr.jsonl` -- a scan and
connect event at the top, one record event per row, a close event at the
bottom -- so existing RecordedBleSource code consumes it unchanged.
"""
from __future__ import annotations

import argparse
import json
import logging
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

# Import DB_CONFIG from the project root (one dir up).
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from db import DB_CONFIG  # noqa: E402

import psycopg2  # noqa: E402

log = logging.getLogger("dump_trace")


def iso_z(dt: datetime) -> str:
    """Render dt as Instant.parse()-friendly UTC ('...Z')."""
    if dt.tzinfo is None:
        raise ValueError(f"naive datetime: {dt}")
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def write_event(out, ev: dict) -> None:
    out.write(json.dumps(ev, separators=(",", ":")) + "\n")


def dump(mac: str, days: int, out_path: Path) -> dict[str, int]:
    """Query each ring.* table and write a JSONL trace. Returns per-type counts."""
    since = datetime.now(timezone.utc) - timedelta(days=days)
    counts: dict[str, int] = {}

    with psycopg2.connect(**DB_CONFIG) as conn, out_path.open("w", encoding="utf-8") as out:
        write_event(out, {"_event": "scan", "macs": [mac]})
        write_event(out, {"_event": "connect", "mac": mac})

        # heart_rate
        with conn.cursor() as cur:
            cur.execute(
                "SELECT timestamp, heart_rate, mode "
                "FROM ring.heart_rate "
                "WHERE mac_address=%s AND timestamp >= %s "
                "ORDER BY timestamp",
                (mac, since),
            )
            n = 0
            for ts, hr, mode in cur:
                write_event(out, {
                    "_event": "record",
                    "type": "HeartRate",
                    "macAddress": mac,
                    "timestamp": iso_z(ts),
                    "heartRate": hr,
                    "mode": mode or 0,
                })
                n += 1
            counts["HeartRate"] = n

        # sleep_summary (one row per night)
        with conn.cursor() as cur:
            cur.execute(
                "SELECT start_time, end_time, deep_sleep_sec, light_sleep_sec, "
                "       rem_sleep_sec, wake_count, wake_duration_sec "
                "FROM ring.sleep_summary "
                "WHERE mac_address=%s AND start_time >= %s "
                "ORDER BY start_time",
                (mac, since),
            )
            n = 0
            for start, end, deep, light, rem, wc, wd in cur:
                write_event(out, {
                    "_event": "record",
                    "type": "SleepSummary",
                    "macAddress": mac,
                    "timestamp": iso_z(start),
                    "startTime": iso_z(start),
                    "endTime": iso_z(end),
                    "deepSleepSec": deep or 0,
                    "lightSleepSec": light or 0,
                    "remSleepSec": rem or 0,
                    "wakeCount": wc or 0,
                    "wakeDurationSec": wd or 0,
                })
                n += 1
            counts["SleepSummary"] = n

        # sleep_segments (many rows per night)
        with conn.cursor() as cur:
            cur.execute(
                "SELECT sleep_summary_start, segment_type, start_time, duration_sec "
                "FROM ring.sleep_segments "
                "WHERE mac_address=%s AND start_time >= %s "
                "ORDER BY start_time",
                (mac, since),
            )
            n = 0
            for summary_start, seg_type, start, dur in cur:
                write_event(out, {
                    "_event": "record",
                    "type": "SleepSegment",
                    "macAddress": mac,
                    "timestamp": iso_z(start),
                    "sleepSummaryStart": iso_z(summary_start),
                    "segmentType": seg_type,
                    "startTime": iso_z(start),
                    "durationSec": dur,
                })
                n += 1
            counts["SleepSegment"] = n

        # combined_health (every-N-minutes snapshot)
        with conn.cursor() as cur:
            cur.execute(
                "SELECT timestamp, heart_rate, spo2, respiratory_rate, "
                "       hrv, cvrr, temperature, steps "
                "FROM ring.combined_health "
                "WHERE mac_address=%s AND timestamp >= %s "
                "ORDER BY timestamp",
                (mac, since),
            )
            n = 0
            for ts, hr, spo2, resp, hrv, cvrr, temp, steps in cur:
                rec = {
                    "_event": "record",
                    "type": "CombinedHealth",
                    "macAddress": mac,
                    "timestamp": iso_z(ts),
                }
                if hr is not None:    rec["heartRate"] = hr
                if spo2 is not None:  rec["spo2"] = spo2
                if resp is not None:  rec["respiratoryRate"] = resp
                if hrv is not None:   rec["hrv"] = hrv
                if cvrr is not None:  rec["cvrr"] = cvrr
                if temp is not None:  rec["temperature"] = float(temp)
                if steps is not None: rec["steps"] = steps
                write_event(out, rec)
                n += 1
            counts["CombinedHealth"] = n

        # temperature (R11M only in practice; R99 has no thermistor)
        with conn.cursor() as cur:
            cur.execute(
                "SELECT timestamp, temperature_c, mode "
                "FROM ring.temperature "
                "WHERE mac_address=%s AND timestamp >= %s "
                "ORDER BY timestamp",
                (mac, since),
            )
            n = 0
            for ts, temp_c, mode in cur:
                write_event(out, {
                    "_event": "record",
                    "type": "Temperature",
                    "macAddress": mac,
                    "timestamp": iso_z(ts),
                    "temperatureC": float(temp_c),
                    "mode": mode or 0,
                })
                n += 1
            counts["Temperature"] = n

        # sport (sessions)
        with conn.cursor() as cur:
            cur.execute(
                "SELECT start_time, end_time, steps, calories, distance "
                "FROM ring.sport "
                "WHERE mac_address=%s AND start_time >= %s "
                "ORDER BY start_time",
                (mac, since),
            )
            n = 0
            for start, end, steps, cal, dist in cur:
                write_event(out, {
                    "_event": "record",
                    "type": "Sport",
                    "macAddress": mac,
                    "timestamp": iso_z(start),
                    "startTime": iso_z(start),
                    "endTime": iso_z(end),
                    "steps": steps or 0,
                    "calories": cal or 0,
                    "distance": dist or 0,
                })
                n += 1
            counts["Sport"] = n

        write_event(out, {"_event": "close"})

    return counts


def main() -> int:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(message)s")

    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--mac", required=True, help="Ring MAC, e.g. 07:35:00:03:8C:FB")
    p.add_argument("--days", type=int, default=14, help="Day-window to dump (default 14).")
    p.add_argument("-o", "--out", type=Path, required=True, help="Output JSONL path.")
    args = p.parse_args()

    args.out.parent.mkdir(parents=True, exist_ok=True)
    counts = dump(args.mac.upper(), args.days, args.out)

    total = sum(counts.values())
    log.info("Wrote %d records over %d days for %s", total, args.days, args.mac)
    for typ, n in counts.items():
        log.info("  %-15s %5d", typ, n)
    log.info("-> %s (%.1f KB)", args.out, args.out.stat().st_size / 1024)
    return 0


if __name__ == "__main__":
    sys.exit(main())
