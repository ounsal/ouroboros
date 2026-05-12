"""
Patient sync: scan in a loop until the target ring advertises, then run sync.
Mirrors what the YuCheng Android SDK does (Reconnect.java/Reconnect2.java):
keep scanning every ~25s until the ring shows up, then connect.
"""
import asyncio
import sys
import logging
from bleak import BleakScanner
from ring_collector import init_db, run_sync

logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(message)s")
log = logging.getLogger("patient")

SCAN_WINDOW = 15.0
MAX_TRIES = 20


async def wait_for_ring(mac: str) -> bool:
    target = mac.upper()
    for attempt in range(1, MAX_TRIES + 1):
        log.info(f"Scan attempt {attempt}/{MAX_TRIES} ({SCAN_WINDOW}s)...")
        devices = await BleakScanner.discover(timeout=SCAN_WINDOW, return_adv=True)
        for addr, (dev, adv) in devices.items():
            if addr.upper() == target:
                rssi = adv.rssi if adv else "?"
                log.info(f"  FOUND {addr} rssi={rssi} name={dev.name}")
                return True
        log.info(f"  not seen yet, sleeping 10s before retry")
        await asyncio.sleep(10)
    return False


async def main():
    if len(sys.argv) < 2:
        print("Usage: python sync_patient.py <MAC>")
        sys.exit(1)
    mac = sys.argv[1]

    log.info("Initializing DB...")
    init_db()

    found = await wait_for_ring(mac)
    if not found:
        log.error(f"Gave up after {MAX_TRIES} scans. Wake the ring (motion / put on finger) and try again.")
        sys.exit(2)

    log.info(f"Ring is advertising. Starting sync...")
    await run_sync(mac)


asyncio.run(main())
