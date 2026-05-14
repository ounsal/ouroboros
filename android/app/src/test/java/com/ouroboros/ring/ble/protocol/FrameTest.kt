package com.ouroboros.ring.ble.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Golden vectors generated from `ring_collector.py` -- if these fail we have
 * diverged from the Python pipeline and history rows will not round-trip.
 */
class FrameTest {

    @Test fun crc_empty() {
        assertEquals(0xFFFF, Frame.crc16(ByteArray(0)))
    }

    @Test fun crc_abc() {
        assertEquals(0xF508, Frame.crc16("ABC".toByteArray(Charsets.US_ASCII)))
    }

    @Test fun build_get_device_info() {
        // build_packet(2, 0, bytes([0x47, 0x43])) in Python => 0200080047436fec
        val got = Frame.build(2, 0, byteArrayOf(0x47, 0x43))
        assertArrayEquals(hex("0200080047436fec"), got)
    }

    @Test fun build_heart_request() {
        // build_packet(5, 6) => 050606008320
        val got = Frame.build(5, 6)
        assertArrayEquals(hex("050606008320"), got)
    }

    @Test fun parse_round_trip() {
        val payload = byteArrayOf(0x01, 0x02, 0x03)
        val pkt = Frame.parse(Frame.build(5, 6, payload))
        assertNotNull(pkt)
        assertEquals(5, pkt!!.group)
        assertEquals(6, pkt.key)
        assertArrayEquals(payload, pkt.payload)
    }

    @Test fun parse_short_returns_null() {
        assertEquals(null, Frame.parse(byteArrayOf(0x01, 0x02)))
    }

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { ((Character.digit(s[it * 2], 16) shl 4) +
                                    Character.digit(s[it * 2 + 1], 16)).toByte() }
}
