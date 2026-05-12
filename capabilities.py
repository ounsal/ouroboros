"""
Query each ring's getSupportFunction capability bitfield (group=2 key=1)
and decode it against the SDK's bit definitions.

This is the ring's own answer to "what hardware features do I have?", as opposed
to inferring from marketing or empirical observation.
"""
import asyncio
import sys
from bleak import BleakScanner

from ring_collector import RingCollector, GROUP_GET, GET_SUPPORT_FUNCTION

RINGS = [
    ("07:35:00:01:F7:26", "R11M"),
    ("07:35:00:03:8C:FB", "R99"),
]

# (byte_index, bit_index, label) -- decoded per DataUnpack.java unpackGetSupportFunction
FLAGS = [
    (0, 6, "sleep tracking"),
    (0, 5, "real-time data upload"),
    (0, 4, "firmware OTA update"),
    (0, 3, "heart rate"),
    (0, 0, "blood pressure"),
    (1, 5, "ECG real-time upload"),
    (1, 4, "ECG history upload"),
    (1, 3, "blood oxygen (SpO2)"),
    (1, 2, "respiratory rate"),
    (1, 1, "HRV"),
    (1, 0, "more sport modes"),
    (8, 0, "temperature (skin thermistor)"),
    (8, 7, "temperature alarm"),
    (8, 6, "temperature axillary test"),
    (9, 0, "temperature calibration"),
    (16, 2, "blood oxygen alarm"),
    (23, 0, "HRV measurement"),
    (25, 7, "MF: blood oxygen"),
    (26, 0, "MF: blood pressure"),
    (26, 1, "MF: heart rate"),
    (26, 2, "MF: blood pressure (accurate mode)"),
    (26, 3, "MF: ECG"),
    (26, 4, "MF: HRV"),
    (26, 5, "MF: temperature"),
]


async def wait_for(mac: str, max_tries: int = 12, window_s: float = 15.0) -> bool:
    target = mac.upper()
    for attempt in range(1, max_tries + 1):
        print(f"  scan {attempt}/{max_tries}...", flush=True)
        devices = await BleakScanner.discover(timeout=window_s, return_adv=True)
        for addr in devices.keys():
            if addr.upper() == target:
                return True
        await asyncio.sleep(8)
    return False


async def query_one(mac: str, label: str) -> None:
    print(f"\n=== {label} ({mac}) ===", flush=True)
    # Outer scan-and-connect loop: if the connect races against the ring going idle,
    # rescan and try again instead of giving up.
    for outer in range(1, 4):
        if not await wait_for(mac):
            print(f"  not found, skipping", flush=True)
            return
        collector = RingCollector(mac)
        try:
            await collector.connect()
        except Exception as e:
            print(f"  connect attempt {outer}/3 failed: {e}", flush=True)
            try:
                await collector.disconnect()
            except Exception:
                pass
            continue

        try:
            await asyncio.sleep(1)
            resp = await collector.send_simple(GROUP_GET, GET_SUPPORT_FUNCTION)
            if not resp:
                print("  no response to getSupportFunction", flush=True)
                return
            payload = resp["payload"]
            print(f"  payload ({len(payload)} bytes): {payload.hex()}\n", flush=True)

            present, missing = [], []
            for byte_i, bit_i, label_s in FLAGS:
                if byte_i >= len(payload):
                    continue
                value = (payload[byte_i] >> bit_i) & 1
                (present if value else missing).append(label_s)
            print(f"  PRESENT ({len(present)}):", flush=True)
            for f in present:
                print(f"    + {f}", flush=True)
            print(f"  MISSING ({len(missing)}):", flush=True)
            for f in missing:
                print(f"    - {f}", flush=True)
            return
        finally:
            try:
                await collector.disconnect()
            except Exception:
                pass
    print(f"  gave up on {label} after 3 connect attempts", flush=True)


async def main():
    target_label = sys.argv[1] if len(sys.argv) > 1 else None
    rings = RINGS if not target_label else [(m, l) for (m, l) in RINGS if l.lower() == target_label.lower() or m == target_label]
    for mac, label in rings:
        try:
            await query_one(mac, label)
        except Exception as e:
            print(f"  [{label}] unexpected error: {e}", flush=True)
        await asyncio.sleep(3)


asyncio.run(main())
