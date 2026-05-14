@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.ouroboros.ring.ble

import android.bluetooth.BluetoothManager
import android.content.Context
import com.juul.kable.Peripheral
import com.juul.kable.Scanner
import com.juul.kable.WriteType
import com.juul.kable.characteristicOf
import kotlin.uuid.Uuid
import com.ouroboros.ring.ble.protocol.Cmd
import com.ouroboros.ring.ble.protocol.DataUnpack
import com.ouroboros.ring.ble.protocol.Frame
import com.ouroboros.ring.ble.protocol.HistoryReader
import com.ouroboros.ring.ble.protocol.toPackets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Kable-backed [BleSource] for a physical YuCheng ring.
 *
 * Wire format and command set are documented in
 * `decompiled/com/yucheng/ycbtsdk/core/DataUnpack.java` and the
 * `ring_collector.py` reference implementation. Slice 1 supports
 * [HistoryType.HEART_RATE] only; the rest land in Slice 2.
 *
 * Connections survive a [BleSession]; close() tears down the GATT and
 * cancels every coroutine launched against the session scope.
 */
class RealBleSource(private val context: Context) : BleSource {

    override suspend fun scan(timeoutMillis: Long): List<String> =
        scanForRings(timeoutMillis).map { it.mac }

    /**
     * Richer pairing-time scan: returns MAC + advertised name + RSSI so the
     * UI can show the user a meaningful pick list.
     *
     * NOTE on filtering: YuCheng rings often DON'T fit their service UUID
     * into the 31-byte advertising payload -- the service is only
     * discoverable after connect. So a service-UUID scan filter returns
     * empty for these rings. We do an unfiltered scan here and gate by
     * either:
     *   - advertised name matching the YuCheng pattern (R<digit>...)
     *   - OR the service UUID actually being advertised (covers any
     *     firmware that does fit it in)
     * That keeps the scan list short without missing the target.
     */
    suspend fun scanForRings(timeoutMillis: Long = 6_000): List<DiscoveredRing> {
        val scanner = Scanner()
        val seen = LinkedHashMap<String, DiscoveredRing>()
        withTimeoutOrNull(timeoutMillis) {
            scanner.advertisements.collect { adv ->
                val name = adv.name
                val nameLooksYuCheng = name != null && YUCHENG_NAME.containsMatchIn(name)
                val advertisesService = adv.uuids.contains(SERVICE_UUID)
                if (!nameLooksYuCheng && !advertisesService) return@collect
                val mac = adv.identifier
                val existing = seen[mac]
                if (existing == null || (adv.rssi != null && (existing.rssi == null || adv.rssi!! > existing.rssi))) {
                    seen[mac] = DiscoveredRing(mac = mac, name = adv.name, rssi = adv.rssi)
                }
            }
        }
        return seen.values.toList()
    }

    override suspend fun connect(mac: String): BleSession {
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val device = btMgr.adapter.getRemoteDevice(mac)
            ?: error("Bluetooth adapter could not resolve $mac")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val peripheral = Peripheral(device)
        peripheral.connect()
        return RealBleSession(mac, peripheral, scope)
    }

    companion object {
        // UUIDs copied verbatim from ring_collector.py.
        val SERVICE_UUID: Uuid = Uuid.parse("be940000-7333-be46-b7ae-689e71722bd5")
        val CHAR_WRITE:   Uuid = Uuid.parse("be940001-7333-be46-b7ae-689e71722bd5")
        val CHAR_NOTIFY:  Uuid = Uuid.parse("be940003-7333-be46-b7ae-689e71722bd5")

        // YuCheng advertised names follow R<model>[suffix] -- e.g. R99, R11M,
        // R02, R06, R09, R10, R11, R12. Matches at start; "R<digit>" is the
        // signature pattern. Doesn't match RingConn (RC...) or other brands.
        private val YUCHENG_NAME = Regex("""^R\d""")
    }
}

private class RealBleSession(
    override val mac: String,
    private val peripheral: Peripheral,
    private val scope: CoroutineScope,
) : BleSession {

    private val writeChar  = characteristicOf(RealBleSource.SERVICE_UUID, RealBleSource.CHAR_WRITE)
    private val notifyChar = characteristicOf(RealBleSource.SERVICE_UUID, RealBleSource.CHAR_NOTIFY)

    // Records flow downstream to whoever called records(). Unlimited because
    // the consumer may take a moment to insert each row into Room.
    private val recordsChannel = Channel<SensorRecord>(Channel.UNLIMITED)

    /**
     * Hot, defragmented packet stream. Built once at session start; both
     * notify characteristics feed in because the ring uses indicate on
     * CHAR_WRITE and notify on CHAR_NOTIFY (see ring_collector.connect).
     */
    private val packets = run {
        // Merge bytes from both notify chars into a single flow before
        // defragmentation. shareIn makes it hot with replay=0; the
        // HistoryReader subscribes before sending a request so nothing is
        // missed.
        val combined = flow<ByteArray> {
            // Two collectors race for emissions -- we serialize them through
            // an UNLIMITED channel so byte ordering within each subscription
            // is preserved.
            val ch = Channel<ByteArray>(Channel.UNLIMITED)
            val j1 = scope.launch { peripheral.observe(writeChar).collect  { ch.send(it) } }
            val j2 = scope.launch { peripheral.observe(notifyChar).collect { ch.send(it) } }
            try {
                for (chunk in ch) emit(chunk)
            } finally {
                j1.cancel(); j2.cancel(); ch.close()
            }
        }
        combined.toPackets().shareIn(scope, SharingStarted.Eagerly, replay = 0)
    }

    private val historyReader = HistoryReader(
        packets = packets,
        sendFrame = { bytes -> peripheral.write(writeChar, bytes, WriteType.WithoutResponse) },
    )

    private var open = true

    override val isOpen: Boolean get() = open

    override fun records() = recordsChannel.consumeAsFlow()

    override suspend fun pullHistory(type: HistoryType) {
        check(open) { "session for $mac is closed" }
        val key = when (type) {
            HistoryType.HEART_RATE     -> Cmd.HEALTH_HISTORY_HEART
            HistoryType.SPORT          -> Cmd.HEALTH_HISTORY_SPORT
            HistoryType.SLEEP          -> Cmd.HEALTH_HISTORY_SLEEP
            HistoryType.BLOOD_PRESSURE -> Cmd.HEALTH_HISTORY_BLOOD
            HistoryType.COMBINED       -> Cmd.HEALTH_HISTORY_ALL
            HistoryType.TEMPERATURE    -> Cmd.HEALTH_HISTORY_TEMP
        }
        val payload = historyReader.requestHistory(key)
        val records: List<SensorRecord> = when (type) {
            HistoryType.HEART_RATE     -> DataUnpack.parseHeart(payload, mac)
            HistoryType.SPORT          -> DataUnpack.parseSport(payload, mac)
            HistoryType.BLOOD_PRESSURE -> DataUnpack.parseBlood(payload, mac)
            HistoryType.COMBINED       -> DataUnpack.parseCombined(payload, mac)
            HistoryType.TEMPERATURE    -> DataUnpack.parseTemperature(payload, mac)
            HistoryType.SLEEP          -> DataUnpack.parseSleep(payload, mac)
        }
        records.forEach { recordsChannel.send(it) }
    }

    override suspend fun close() {
        if (!open) return
        open = false
        // Kable's disconnect can hang on some Android stacks if the GATT
        // teardown handshake is half-complete (observed on a Samsung S24 with
        // a YuCheng R99 -- writes succeeded, then disconnect never returned).
        // Cap it so the rest of the cleanup ALWAYS runs.
        withTimeoutOrNull(2_500) { runCatching { peripheral.disconnect() } }
        runCatching { recordsChannel.close() }
        runCatching { scope.cancel() }
        android.util.Log.i("Ouroboros", "BLE session close() returned for $mac")
    }
}
