package com.ouroboros.ring.ble

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Kable-backed [BleSource] for the physical ring.
 *
 * STATUS: skeleton only -- the GATT handshake, command framing, and
 * DataUnpack parsing port from `ring_collector.py` lands in subsequent
 * commits. This file exists so the DI wiring and emulator/real split are
 * already in place when the real protocol code drops in.
 *
 * See docs/BLE-INTERFACE.md for the contract and
 * `decompiled/com/yucheng/ycbtsdk/core/DataUnpack.java` for the record
 * layouts the parser must implement.
 */
class RealBleSource : BleSource {

    override suspend fun scan(timeoutMillis: Long): List<String> {
        TODO("Kable scan: Scanner { filters { ServiceUuid(...) } }.advertisements " +
                "collected for timeoutMillis, returning unique peripheral addresses.")
    }

    override suspend fun connect(mac: String): BleSession {
        TODO("Kable connect: Peripheral(mac) { onConnected handshake }; " +
                "complete GATT, set up the YuCheng write/notify characteristics, " +
                "return a RealBleSession.")
    }
}

@Suppress("unused")
private class RealBleSession(override val mac: String) : BleSession {
    override val isOpen: Boolean get() = TODO()
    override fun records(): Flow<SensorRecord> = emptyFlow()
    override suspend fun pullHistory(type: HistoryType) = TODO()
    override suspend fun close() = TODO()
}
