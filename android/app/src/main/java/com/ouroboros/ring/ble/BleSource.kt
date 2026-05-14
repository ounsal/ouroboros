package com.ouroboros.ring.ble

import kotlinx.coroutines.flow.Flow

/**
 * Abstraction over the YuCheng ring BLE protocol.
 *
 * Two implementations satisfy this interface:
 *   - [RealBleSource]: backed by Kable, talks to a physical ring.
 *   - [RecordedBleSource]: replays a captured JSONL trace, for emulator/CI.
 *
 * See docs/BLE-INTERFACE.md for the full spec.
 */
interface BleSource {
    /**
     * Briefly scan for nearby ring-shaped peripherals and return their MACs.
     * Real impl uses Android BLE scan; recorded impl returns the MAC(s)
     * present in its fixture file.
     */
    suspend fun scan(timeoutMillis: Long = 5_000): List<String>

    /**
     * Connect to the ring at [mac] and complete the GATT handshake.
     * Suspends until the session is ready to receive commands.
     * Throws on failure; never returns a half-open session.
     */
    suspend fun connect(mac: String): BleSession
}

interface BleSession {
    val mac: String
    val isOpen: Boolean

    /** Cold flow of decoded records emitted during this session. */
    fun records(): Flow<SensorRecord>

    /**
     * Request a history pull for the given record type. Suspends until the
     * ring's multi-chunk response is fully received and parsed; the decoded
     * records are pushed through [records].
     */
    suspend fun pullHistory(type: HistoryType)

    /** Close the GATT connection. Idempotent. */
    suspend fun close()
}

enum class HistoryType {
    HEART_RATE, SLEEP, COMBINED, BLOOD_PRESSURE, SPORT, TEMPERATURE,
}

/**
 * Advertisement-time view of a nearby ring. Returned by the pairing scan;
 * the user picks one of these and we persist the MAC.
 */
data class DiscoveredRing(
    val mac: String,
    val name: String?,
    val rssi: Int?,
)
