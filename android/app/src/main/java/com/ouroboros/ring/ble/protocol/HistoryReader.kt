package com.ouroboros.ring.ble.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Port of `ring_collector.RingCollector.request_history`.
 *
 * Pull pattern:
 *   - Send (group=5, key=K).
 *   - Ring may reply on key=K with meta (count etc.) -- logged, ignored.
 *   - Ring streams data on key=K+15 (continuation).
 *   - Ring sends terminator on key=0x80.
 *   - We concat all K+15 payloads. Idle timeout (no packet within
 *     [idleTimeoutMs]) is a fallback if the terminator never arrives.
 *
 * [packets] MUST be a hot flow (SharedFlow / channelFlow) -- a cold flow
 * would be re-collected from scratch on each receive() call. The session
 * owner is responsible for making it hot.
 */
class HistoryReader(
    private val packets: Flow<Frame.Packet>,
    private val sendFrame: suspend (ByteArray) -> Unit,
) {
    suspend fun requestHistory(
        key: Int,
        idleTimeoutMs: Long = 8_000,
        hardTimeoutMs: Long = 600_000,
    ): ByteArray = coroutineScope {
        val chunkKey = key + 15
        val ch = Channel<Frame.Packet>(Channel.UNLIMITED)

        // Subscribe BEFORE sending the request -- otherwise immediate ring
        // replies can race the subscription and get dropped.
        val collector = packets
            .filter { it.group == Cmd.GROUP_HEALTH }
            .onEach { ch.send(it) }
            .launchIn(this)

        try {
            sendFrame(Frame.build(Cmd.GROUP_HEALTH, key))

            val chunks = ArrayList<Byte>(4096)
            withTimeoutOrNull(hardTimeoutMs) {
                while (true) {
                    val pkt = withTimeoutOrNull(idleTimeoutMs) { ch.receive() } ?: break
                    when (pkt.key) {
                        chunkKey -> for (b in pkt.payload) chunks.add(b)
                        Cmd.HEALTH_HISTORY_BLOCK -> break
                        else -> Unit  // meta on `key`, or unrelated -- ignore
                    }
                }
            }
            ByteArray(chunks.size) { chunks[it] }
        } catch (e: CancellationException) {
            throw e
        } finally {
            collector.cancel()
            ch.close()
        }
    }
}
