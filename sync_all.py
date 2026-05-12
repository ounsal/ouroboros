"""
Sync all known rings sequentially. Idempotent: DB UNIQUE constraints
on (mac_address, timestamp) make repeat runs safe.

Designed for Windows Task Scheduler — runs unattended, logs to logs/ folder.
"""
import asyncio
import logging
import os
import sys
from datetime import datetime
from bleak import BleakScanner
from ring_collector import init_db, run_sync

RINGS = [
    ("07:35:00:01:F7:26", "R11M"),
    ("07:35:00:03:8C:FB", "R99"),
]

SCAN_WINDOW = 15.0
MAX_TRIES_PER_RING = 8
SLEEP_BETWEEN_TRIES = 10

LOG_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "logs")
os.makedirs(LOG_DIR, exist_ok=True)
LOG_PATH = os.path.join(LOG_DIR, f"sync_{datetime.now().strftime('%Y%m%d_%H%M%S')}.log")

class FlushingFileHandler(logging.FileHandler):
    """FileHandler that flushes after every write. Default FileHandler buffers
    aggressively when stdout isn't a tty (i.e. running under Task Scheduler),
    making logs invisible until the process exits."""
    def emit(self, record):
        super().emit(record)
        self.flush()


logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
    handlers=[FlushingFileHandler(LOG_PATH, encoding="utf-8"), logging.StreamHandler()],
    force=True,  # override ring_collector.py's basicConfig (which runs at import time)
)
log = logging.getLogger("sync_all")


async def wait_for_ring(mac: str, label: str) -> bool:
    target = mac.upper()
    for attempt in range(1, MAX_TRIES_PER_RING + 1):
        log.info(f"[{label}] scan {attempt}/{MAX_TRIES_PER_RING}...")
        try:
            devices = await BleakScanner.discover(timeout=SCAN_WINDOW, return_adv=True)
        except Exception as e:
            log.warning(f"[{label}] scan error: {e}")
            await asyncio.sleep(SLEEP_BETWEEN_TRIES)
            continue
        for addr, (dev, adv) in devices.items():
            if addr.upper() == target:
                rssi = adv.rssi if adv else "?"
                log.info(f"[{label}] FOUND {addr} rssi={rssi}")
                return True
        await asyncio.sleep(SLEEP_BETWEEN_TRIES)
    return False


async def sync_one(mac: str, label: str) -> bool:
    log.info(f"=== {label} ({mac}) ===")
    if not await wait_for_ring(mac, label):
        log.warning(f"[{label}] not found after {MAX_TRIES_PER_RING} scans, skipping")
        return False
    try:
        await run_sync(mac)
        log.info(f"[{label}] sync ok")
        return True
    except Exception as e:
        log.error(f"[{label}] sync failed: {e}", exc_info=True)
        return False


async def main():
    log.info(f"=== sync_all started, log: {LOG_PATH} ===")
    init_db()
    results = {}
    for mac, label in RINGS:
        results[label] = await sync_one(mac, label)
        await asyncio.sleep(5)
    log.info(f"=== sync_all complete: {results} ===")
    return 0 if any(results.values()) else 1


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
