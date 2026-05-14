package com.ouroboros.ring.ble

import android.content.Context
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Replays a JSONL fixture from the app's assets/ directory. Emulator-friendly
 * implementation of [BleSource] -- needs zero real Bluetooth hardware.
 *
 * Trace format (one JSON object per line):
 *   {"_event":"scan", "macs":["..."]}
 *   {"_event":"connect", "mac":"..."}
 *   {"_event":"record", "type":"HeartRate", "macAddress":"...", "timestamp":"...", ...}
 *   {"_event":"close"}
 *
 * Pacing: records are pushed as fast as the consumer reads them. Real-time
 * gaps from the trace are NOT preserved -- tests that depend on timing
 * should mock the clock instead.
 */
class RecordedBleSource(
    private val context: Context,
    private val assetPath: String = "traces/sample_hr.jsonl",
) : BleSource {

    private val json = Json {
        ignoreUnknownKeys = true
        classDiscriminator = "type"
    }

    private val events: List<TraceEvent> by lazy { loadTrace() }

    override suspend fun scan(timeoutMillis: Long): List<String> =
        events.filterIsInstance<TraceEvent.Scan>().flatMap { it.macs }.distinct()

    override suspend fun connect(mac: String): BleSession {
        require(events.any { it is TraceEvent.Connect && it.mac == mac }) {
            "Trace $assetPath has no connect event for $mac"
        }
        return RecordedSession(mac, events)
    }

    private fun loadTrace(): List<TraceEvent> {
        val lines = context.assets.open(assetPath).bufferedReader().useLines { it.toList() }
        return lines
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") }
            .map { parseEvent(it) }
    }

    private fun parseEvent(line: String): TraceEvent {
        val obj = json.parseToJsonElement(line).jsonObject
        return when (val ev = obj["_event"]?.jsonPrimitive?.content) {
            "scan" -> TraceEvent.Scan(
                macs = (obj["macs"] as? kotlinx.serialization.json.JsonArray)
                    ?.map { it.jsonPrimitive.content }
                    ?: emptyList()
            )
            "connect" -> TraceEvent.Connect(
                mac = obj.getValue("mac").jsonPrimitive.content
            )
            "record" -> {
                // Strip the _event field, decode the rest as SensorRecord.
                val stripped = JsonObject(obj.filterKeys { it != "_event" })
                TraceEvent.Record(json.decodeFromJsonElement(SensorRecord.serializer(), stripped))
            }
            "close" -> TraceEvent.Close
            else -> error("Unknown trace event: $ev in line: $line")
        }
    }
}

private sealed interface TraceEvent {
    data class Scan(val macs: List<String>) : TraceEvent
    data class Connect(val mac: String) : TraceEvent
    data class Record(val record: SensorRecord) : TraceEvent
    object Close : TraceEvent
}

private class RecordedSession(
    override val mac: String,
    private val events: List<TraceEvent>,
) : BleSession {

    // Unlimited channel: send() never suspends. close() completes the consuming
    // flow naturally, so callers can `collectJob.join()` once close() returns.
    private val channel = Channel<SensorRecord>(Channel.UNLIMITED)
    private var open = true

    override val isOpen: Boolean get() = open

    override fun records(): Flow<SensorRecord> = channel.consumeAsFlow()

    override suspend fun pullHistory(type: HistoryType) {
        check(open) { "session for $mac is closed" }
        events.asSequence()
            .filterIsInstance<TraceEvent.Record>()
            .map { it.record }
            .filter { it.macAddress == mac && isWantedBy(type, it) }
            .forEach { channel.send(it) }
    }

    override suspend fun close() {
        if (!open) return
        open = false
        channel.close()
    }

    /**
     * Mirror the real BLE flow: a SLEEP pull yields both summaries AND their
     * segments because [com.ouroboros.ring.ble.protocol.DataUnpack.parseSleep]
     * returns a mixed list per block. The other types are 1:1.
     */
    private fun isWantedBy(type: HistoryType, rec: SensorRecord): Boolean = when (type) {
        HistoryType.HEART_RATE     -> rec is SensorRecord.HeartRate
        HistoryType.SLEEP          -> rec is SensorRecord.SleepSummary || rec is SensorRecord.SleepSegment
        HistoryType.COMBINED       -> rec is SensorRecord.CombinedHealth
        HistoryType.BLOOD_PRESSURE -> rec is SensorRecord.BloodPressure
        HistoryType.SPORT          -> rec is SensorRecord.Sport
        HistoryType.TEMPERATURE    -> rec is SensorRecord.Temperature
    }
}
