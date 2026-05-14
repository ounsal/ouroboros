package com.ouroboros.ring.ble.protocol

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FrameDefragmenterTest {

    @Test fun whole_frame_in_single_chunk() = runTest {
        val frame = Frame.build(5, 6, byteArrayOf(0x01, 0x02))
        val packets = flowOf(frame).toPackets().toList()
        assertEquals(1, packets.size)
        assertEquals(5, packets[0].group)
        assertEquals(6, packets[0].key)
        assertArrayEquals(byteArrayOf(0x01, 0x02), packets[0].payload)
    }

    @Test fun frame_split_across_chunks() = runTest {
        // Force a 4-byte head (so totalLen is parseable) and a tail.
        val frame = Frame.build(5, 21, ByteArray(40) { it.toByte() })
        val head = frame.copyOfRange(0, 4)
        val mid  = frame.copyOfRange(4, 25)
        val tail = frame.copyOfRange(25, frame.size)

        val packets = flowOf(head, mid, tail).toPackets().toList()
        assertEquals(1, packets.size)
        assertEquals(21, packets[0].key)
        assertArrayEquals(ByteArray(40) { it.toByte() }, packets[0].payload)
    }

    @Test fun two_back_to_back_frames() = runTest {
        val a = Frame.build(5, 6, byteArrayOf(0x10))
        val b = Frame.build(5, 21, byteArrayOf(0x20, 0x21))
        val packets = flowOf(a, b).toPackets().toList()
        assertEquals(2, packets.size)
        assertEquals(6, packets[0].key)
        assertEquals(21, packets[1].key)
    }

    @Test fun short_chunk_with_empty_buf_is_dropped() = runTest {
        // 3-byte chunk while buf is empty -> we can't read totalLen, so it's
        // dropped. Then a complete frame arrives and parses cleanly.
        val good = Frame.build(5, 6, byteArrayOf(0x42))
        val packets = flowOf(byteArrayOf(0x01, 0x02, 0x03), good).toPackets().toList()
        assertEquals(1, packets.size)
        assertEquals(6, packets[0].key)
    }
}
