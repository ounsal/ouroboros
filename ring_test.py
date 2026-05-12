"""
R11M Ring - Quick test with corrected protocol.
Key findings:
- Responses come on be940001 (indicate), not be940003
- getDeviceInfo requires payload [0x47, 0x43] ("GC")
- Commands use sendSingleData2Device -> groupType=1 (Group_Single)
"""

import asyncio
import logging
import struct
from datetime import datetime, timezone
from bleak import BleakClient, BleakScanner

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
log = logging.getLogger("test")

MAC = "07:35:00:01:F7:26"
CHAR_WRITE = "be940001-7333-be46-b7ae-689e71722bd5"
CHAR_INDICATE = "be940001-7333-be46-b7ae-689e71722bd5"
CHAR_NOTIFY = "be940003-7333-be46-b7ae-689e71722bd5"


def crc16(data: bytes) -> int:
    crc = 0xFFFF
    for b in data:
        crc = crc & 0xFFFF
        crc = ((crc >> 8) & 0xFF) | ((crc << 8) & 0xFF00)
        crc ^= b & 0xFF
        crc ^= (crc & 0xFF) >> 4
        crc ^= (crc << 12) & 0xFFFF
        crc ^= ((crc & 0xFF) << 5) & 0xFFFF
    return crc & 0xFFFF


def build_packet(group: int, key: int, payload: bytes = b"") -> bytes:
    total_len = len(payload) + 6
    body = bytes([group, key, total_len & 0xFF, (total_len >> 8) & 0xFF]) + payload
    crc = crc16(body)
    return body + bytes([crc & 0xFF, (crc >> 8) & 0xFF])


# Response accumulator
response_buf = bytearray()
response_event = asyncio.Event()


def on_indicate(sender, data):
    global response_buf
    uuid = str(sender.uuid) if hasattr(sender, 'uuid') else str(sender)
    short = uuid[-8:]
    log.info(f"  << [{short}] [{len(data)}] {data.hex()}")

    if short == "722bd5":  # be940001
        response_buf.extend(data)
        if len(response_buf) >= 4:
            expected = (response_buf[2] & 0xFF) | ((response_buf[3] & 0xFF) << 8)
            if len(response_buf) >= expected:
                response_event.set()


async def send_and_wait(client, group, key, payload=b"", timeout=5.0):
    global response_buf
    response_buf = bytearray()
    response_event.clear()

    pkt = build_packet(group, key, payload)
    log.info(f"  >> [{len(pkt)}] {pkt.hex()} (group={group}, key={key})")
    await client.write_gatt_char(CHAR_WRITE, pkt, response=False)

    try:
        await asyncio.wait_for(response_event.wait(), timeout=timeout)
        resp = bytes(response_buf)
        group_r = resp[0]
        key_r = resp[1]
        total_len = (resp[2] & 0xFF) | ((resp[3] & 0xFF) << 8)
        payload_r = resp[4:total_len - 2] if total_len > 6 else b""
        log.info(f"  Response: group={group_r}, key={key_r}, len={total_len}, payload=[{len(payload_r)}] {payload_r.hex()}")
        return payload_r
    except asyncio.TimeoutError:
        log.warning(f"  Timeout!")
        return None


async def main():
    # Try scan first, fall back to direct MAC connection
    log.info("Scanning for ring...")
    device = await BleakScanner.find_device_by_filter(
        lambda d, adv: d.name and "R11M" in d.name,
        timeout=10.0,
    )
    if device:
        addr = device.address
        log.info(f"Found via scan: {device.name} [{addr}]")
    else:
        addr = MAC
        log.info(f"Not found via scan, trying direct connect to {addr}...")
    log.info(f"Connecting...")
    async with BleakClient(addr, timeout=30.0) as client:
        log.info(f"Connected! MTU={client.mtu_size}")

        # Subscribe to indications on be940001 and be940003
        await client.start_notify(CHAR_INDICATE, on_indicate)
        await client.start_notify(CHAR_NOTIFY, on_indicate)
        log.info("Subscribed to notifications")
        await asyncio.sleep(1)

        # 1. GET DeviceInfo (group=2, key=0, payload="GC")
        log.info("\n=== GET DeviceInfo ===")
        result = await send_and_wait(client, 0x02, 0x00, bytes([0x47, 0x43]))

        # 2. SET Time (group=1, key=0)
        now = datetime.now()
        time_payload = bytes([
            now.year & 0xFF, (now.year >> 8) & 0xFF,
            now.month, now.day, now.hour, now.minute, now.second,
            now.weekday()  # 0=Monday
        ])
        log.info("\n=== SET Time ===")
        result = await send_and_wait(client, 0x01, 0x00, time_payload)

        # 3. GET Support Functions (group=2, key=1)
        log.info("\n=== GET SupportFunction ===")
        result = await send_and_wait(client, 0x02, 0x01, bytes([0x47, 0x43]))

        # 4. GET Current Steps (group=2, key=12)
        log.info("\n=== GET NowStep ===")
        result = await send_and_wait(client, 0x02, 0x0C)

        # 5. Health History - Heart Rate (group=5, key=6)
        log.info("\n=== HEALTH HistoryHeart ===")
        result = await send_and_wait(client, 0x05, 0x06, timeout=15.0)

        # 6. Health History - Sport (group=5, key=2)
        log.info("\n=== HEALTH HistorySport ===")
        result = await send_and_wait(client, 0x05, 0x02, timeout=15.0)

        # 7. Health History - Combined (group=5, key=9)
        log.info("\n=== HEALTH HistoryAll ===")
        result = await send_and_wait(client, 0x05, 0x09, timeout=15.0)

        # 8. GET AllRealData (group=2, key=32)
        log.info("\n=== GET AllRealData ===")
        result = await send_and_wait(client, 0x02, 0x20)

        log.info("\nDone!")


asyncio.run(main())
