package com.ouroboros.ring.ble

import kotlinx.datetime.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Decoded sensor record. Field names mirror the Postgres `ring.*` schema so
 * the storage layer is a thin translation.
 *
 * Serialization is used by [RecordedBleSource] to read JSONL fixture lines.
 * Real BLE bytes never round-trip through JSON.
 */
@Serializable
sealed interface SensorRecord {
    val macAddress: String
    val timestamp: Instant

    @Serializable
    @SerialName("HeartRate")
    data class HeartRate(
        override val macAddress: String,
        override val timestamp: Instant,
        val heartRate: Int,
        val mode: Int = 0,
    ) : SensorRecord

    @Serializable
    @SerialName("SleepSummary")
    data class SleepSummary(
        override val macAddress: String,
        override val timestamp: Instant,   // == startTime
        val startTime: Instant,
        val endTime: Instant,
        val deepSleepSec: Int,
        val lightSleepSec: Int,
        val remSleepSec: Int,
        val wakeCount: Int,
        val wakeDurationSec: Int,
    ) : SensorRecord

    @Serializable
    @SerialName("SleepSegment")
    data class SleepSegment(
        override val macAddress: String,
        override val timestamp: Instant,   // == startTime
        val sleepSummaryStart: Instant,
        val segmentType: String,           // "deep" | "light" | "rem" | "awake"
        val startTime: Instant,
        val durationSec: Int,
    ) : SensorRecord

    @Serializable
    @SerialName("CombinedHealth")
    data class CombinedHealth(
        override val macAddress: String,
        override val timestamp: Instant,
        val heartRate: Int? = null,
        val spo2: Int? = null,
        val respiratoryRate: Int? = null,
        val hrv: Int? = null,
        val cvrr: Int? = null,
        val temperature: Float? = null,
        val steps: Int? = null,
    ) : SensorRecord

    @Serializable
    @SerialName("Temperature")
    data class Temperature(
        override val macAddress: String,
        override val timestamp: Instant,
        val temperatureC: Float,
        val mode: Int = 0,
    ) : SensorRecord

    @Serializable
    @SerialName("Sport")
    data class Sport(
        override val macAddress: String,
        override val timestamp: Instant,   // == startTime
        val startTime: Instant,
        val endTime: Instant,
        val steps: Int,
        val calories: Int,
        val distance: Int,
    ) : SensorRecord

    @Serializable
    @SerialName("BloodPressure")
    data class BloodPressure(
        override val macAddress: String,
        override val timestamp: Instant,
        val mode: Int,
        val heartRate: Int? = null,
    ) : SensorRecord
}
