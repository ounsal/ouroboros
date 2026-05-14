package com.ouroboros.ring.ble.protocol

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Reassemble fragmented BLE notifications into complete YuCheng frames.
 *
 * The ring sends frames up to ~512 bytes, but the GATT MTU usually splits
 * them into ~20-byte chunks. The header carries totalLen at bytes [2..3],
 * so we read totalLen from the first chunk, accumulate until the buffer
 * has totalLen bytes, then emit one [Frame.Packet] and reset.
 *
 * If a chunk smaller than 4 bytes arrives with an empty buffer it is
 * silently dropped -- matches `ring_collector._on_notify`. Malformed
 * frames (bad totalLen) reset the buffer and re-sync on the next chunk
 * that looks like a header.
 */
fun Flow<ByteArray>.toPackets(): Flow<Frame.Packet> = flow {
    val buf = ArrayList<Byte>(512)
    var expected = 0
    collect { chunk ->
        if (buf.isEmpty()) {
            if (chunk.size < 4) return@collect
            expected = (chunk[2].toInt() and 0xFF) or ((chunk[3].toInt() and 0xFF) shl 8)
            if (expected < 6 || expected > 4096) return@collect  // implausible; resync
        }
        for (b in chunk) buf.add(b)
        if (expected in 1..buf.size) {
            val frame = ByteArray(expected) { buf[it] }
            val pkt = Frame.parse(frame)
            buf.clear()
            expected = 0
            if (pkt != null) emit(pkt)
        }
    }
}
