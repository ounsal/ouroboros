"""
R11M Ring - BLE Debug/Discovery Tool
Connects and dumps all services, characteristics, and tries various write approaches.
"""

import asyncio
import logging
from bleak import BleakClient

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
log = logging.getLogger("debug")

MAC = "07:35:00:01:F7:26"

# All characteristics we know about
CHARS = {
    "be940001-7333-be46-b7ae-689e71722bd5": "YC_WRITE (Write+WNR+Indicate)",
    "be940002-7333-be46-b7ae-689e71722bd5": "YC_WRITE2 (WNR only)",
    "be940003-7333-be46-b7ae-689e71722bd5": "YC_NOTIFY (Notify)",
    "0000ae01-0000-1000-8000-00805f9b34fb": "JL_WRITE (WNR)",
    "0000ae02-0000-1000-8000-00805f9b34fb": "JL_NOTIFY (Notify)",
    "6e400002-b5a3-f393-e0a9-e50e24dcca9e": "UART_RX (Write+WNR)",
    "6e400003-b5a3-f393-e0a9-e50e24dcca9e": "UART_TX (Notify)",
    "00002a37-0000-1000-8000-00805f9b34fb": "HR_MEASUREMENT (Notify)",
}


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


def on_notify(sender, data):
    uuid = str(sender.uuid) if hasattr(sender, 'uuid') else str(sender)
    name = CHARS.get(uuid, uuid)
    log.info(f"  << NOTIFY [{name}] [{len(data)}] {data.hex()}")


async def main():
    log.info(f"Connecting to {MAC}...")
    async with BleakClient(MAC) as client:
        log.info(f"Connected! MTU={client.mtu_size}")

        # Enumerate all services and characteristics
        log.info("\n=== GATT Service Tree ===")
        for service in client.services:
            log.info(f"  Service: {service.uuid}")
            for char in service.characteristics:
                props = ", ".join(char.properties)
                name = CHARS.get(str(char.uuid), "")
                log.info(f"    Char: {char.uuid} [{props}] {name}")

        # Subscribe to ALL notify/indicate characteristics
        subscribed = []
        for service in client.services:
            for char in service.characteristics:
                if "notify" in char.properties or "indicate" in char.properties:
                    try:
                        await client.start_notify(char.uuid, on_notify)
                        log.info(f"  Subscribed to {char.uuid}")
                        subscribed.append(str(char.uuid))
                    except Exception as e:
                        log.warning(f"  Failed to subscribe {char.uuid}: {e}")

        log.info("\n=== Listening for 5s (passive) ===")
        await asyncio.sleep(5)

        # Try sending device info command on be940001 (write-no-response)
        cmd = build_packet(0x02, 0x00)  # Get DeviceInfo
        log.info(f"\n=== Sending GET DeviceInfo on be940001 (write-no-resp) ===")
        log.info(f"  >> {cmd.hex()}")
        try:
            await client.write_gatt_char("be940001-7333-be46-b7ae-689e71722bd5", cmd, response=False)
            log.info("  Sent OK (write-no-resp)")
        except Exception as e:
            log.warning(f"  Failed: {e}")
        await asyncio.sleep(3)

        # Try same command with write-with-response
        log.info(f"\n=== Sending GET DeviceInfo on be940001 (write-with-resp) ===")
        try:
            await client.write_gatt_char("be940001-7333-be46-b7ae-689e71722bd5", cmd, response=True)
            log.info("  Sent OK (write-with-resp)")
        except Exception as e:
            log.warning(f"  Failed: {e}")
        await asyncio.sleep(3)

        # Try on be940002 (write-no-response only)
        log.info(f"\n=== Sending GET DeviceInfo on be940002 (write-no-resp) ===")
        try:
            await client.write_gatt_char("be940002-7333-be46-b7ae-689e71722bd5", cmd, response=False)
            log.info("  Sent OK")
        except Exception as e:
            log.warning(f"  Failed: {e}")
        await asyncio.sleep(3)

        # Try on JL characteristic ae01
        log.info(f"\n=== Sending GET DeviceInfo on ae01 (JL write) ===")
        try:
            await client.write_gatt_char("0000ae01-0000-1000-8000-00805f9b34fb", cmd, response=False)
            log.info("  Sent OK")
        except Exception as e:
            log.warning(f"  Failed: {e}")
        await asyncio.sleep(3)

        # Try on UART RX
        log.info(f"\n=== Sending GET DeviceInfo on UART RX (6e400002) ===")
        try:
            await client.write_gatt_char("6e400002-b5a3-f393-e0a9-e50e24dcca9e", cmd, response=False)
            log.info("  Sent OK")
        except Exception as e:
            log.warning(f"  Failed: {e}")
        await asyncio.sleep(3)

        # Try reading be940001
        log.info(f"\n=== Reading be940001 ===")
        try:
            val = await client.read_gatt_char("be940001-7333-be46-b7ae-689e71722bd5")
            log.info(f"  Read: {val.hex()}")
        except Exception as e:
            log.warning(f"  Can't read: {e}")

        log.info("\n=== Final listen 5s ===")
        await asyncio.sleep(5)

        log.info("Done.")


asyncio.run(main())
