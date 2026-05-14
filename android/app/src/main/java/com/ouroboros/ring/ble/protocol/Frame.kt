package com.ouroboros.ring.ble.protocol

/**
 * YuCheng BLE frame codec. Direct port of `ring_collector.py` (crc16,
 * build_packet, parse_packet). Pure Kotlin -- runs on the unit-test JVM.
 *
 * Frame layout (little-endian):
 *   [0]      group       (1 byte)
 *   [1]      key         (1 byte)
 *   [2..3]   totalLen    (uint16; includes header + payload + crc)
 *   [4..n-3] payload     (totalLen - 6 bytes)
 *   [n-2..n] crc16       (uint16; computed over bytes [0..n-3])
 */
object Frame {

    fun crc16(data: ByteArray): Int {
        var crc = 0xFFFF
        for (raw in data) {
            crc = crc and 0xFFFF
            crc = ((crc ushr 8) and 0xFF) or ((crc shl 8) and 0xFF00)
            crc = crc xor (raw.toInt() and 0xFF)
            crc = crc xor ((crc and 0xFF) ushr 4)
            crc = crc xor ((crc shl 12) and 0xFFFF)
            crc = crc xor (((crc and 0xFF) shl 5) and 0xFFFF)
        }
        return crc and 0xFFFF
    }

    fun build(group: Int, key: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val total = payload.size + 6
        val body = ByteArray(payload.size + 4)
        body[0] = group.toByte()
        body[1] = key.toByte()
        body[2] = (total and 0xFF).toByte()
        body[3] = ((total ushr 8) and 0xFF).toByte()
        payload.copyInto(body, 4)
        val c = crc16(body)
        return body + byteArrayOf((c and 0xFF).toByte(), ((c ushr 8) and 0xFF).toByte())
    }

    data class Packet(val group: Int, val key: Int, val payload: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Packet) return false
            return group == other.group && key == other.key && payload.contentEquals(other.payload)
        }
        override fun hashCode(): Int {
            var r = group; r = 31 * r + key; r = 31 * r + payload.contentHashCode(); return r
        }
    }

    /**
     * Parse a single complete frame. Returns null if [data] is too short or
     * claims a totalLen larger than the buffer. Does NOT verify the CRC --
     * BLE notifications are already CRC-protected at the link layer, and the
     * Python pipeline ([[ring_collector.py#parse_packet]]) does not check it
     * either. Add validation here only if we observe corruption.
     */
    fun parse(data: ByteArray): Packet? {
        if (data.size < 6) return null
        val group = data[0].toInt() and 0xFF
        val key = data[1].toInt() and 0xFF
        val totalLen = (data[2].toInt() and 0xFF) or ((data[3].toInt() and 0xFF) shl 8)
        if (totalLen > data.size || totalLen < 6) return null
        val payload = data.copyOfRange(4, totalLen - 2)
        return Packet(group, key, payload)
    }
}

/** Group + key constants from `ring_collector.py`. */
object Cmd {
    const val GROUP_SETTING = 1
    const val GROUP_GET = 2
    const val GROUP_HEALTH = 5

    const val GET_DEVICE_INFO = 0

    const val HEALTH_HISTORY_SPORT = 2
    const val HEALTH_HISTORY_SLEEP = 4
    const val HEALTH_HISTORY_HEART = 6
    const val HEALTH_HISTORY_BLOOD = 8
    const val HEALTH_HISTORY_ALL = 9
    const val HEALTH_HISTORY_TEMP = 30
    const val HEALTH_HISTORY_BLOCK = 128  // terminator key

    /**
     * Ring epoch = Unix ts of 2000-01-01 00:00:00 UTC. Records store
     * "seconds since YC_EPOCH" as a uint32-LE. The ring's clock is set in
     * UTC (see ring_collector.set_time docstring); if we ever set it from
     * naive local time, history timestamps come back offset.
     */
    const val YC_EPOCH_SECONDS = 946_684_800L
}
