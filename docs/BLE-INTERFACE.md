# BleSource: the Android BLE abstraction

The single most important interface in the Android app. Lets us write
~90% of the code against a recorded trace in the emulator, and only
switch to a real ring on the physical Samsung when we want to test the
BLE plumbing itself.

This document is the spec. The actual Kotlin files land in
`android/app/src/main/kotlin/com/ouroboros/ring/ble/` once Android
Studio scaffolds the project.

## Principles

1. **Two interchangeable implementations.** `RealBleSource` (Kable) and
   `RecordedBleSource` (file replay) satisfy the same interface. The app
   chooses by build flavour or DI binding.
2. **Decoded records, not raw bytes.** The interface emits structured
   sensor records. Protocol parsing lives behind the interface, not in
   front of it. That keeps callers oblivious to YuCheng's framing.
3. **Cold flows.** Records arrive on a Kotlin `Flow<SensorRecord>` that
   only emits while the session is open. No callbacks, no global state.
4. **Suspending lifecycle.** `connect()` returns when the session is
   actually usable. `close()` is idempotent and waits for the GATT
   teardown.

## Interface

```kotlin
package com.ouroboros.ring.ble

import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.Instant

/**
 * Abstraction over the YuCheng ring BLE protocol.
 *
 * Implementations:
 *   RealBleSource     - backed by Kable; talks to a physical ring.
 *   RecordedBleSource - replays a captured JSONL trace; for emulator/CI.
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
     * Request a history pull for the given record type. Suspends until
     * the ring's multi-chunk response is fully received and parsed; the
     * decoded records are pushed through [records].
     */
    suspend fun pullHistory(type: HistoryType)

    /** Close the GATT connection. Idempotent. */
    suspend fun close()
}

enum class HistoryType {
    HEART_RATE, SLEEP, COMBINED, BLOOD_PRESSURE, SPORT, TEMPERATURE,
}
```

## SensorRecord types

Column names match `ring.*` Postgres columns so that the storage layer
(Room entities + the REST sync push) is a thin translation.

```kotlin
sealed interface SensorRecord {
    val macAddress: String
    val timestamp: Instant   // for non-instant records, this is startTime

    data class HeartRate(
        override val macAddress: String,
        override val timestamp: Instant,
        val heartRate: Int,
        val mode: Int,
    ) : SensorRecord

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

    data class SleepSegment(
        override val macAddress: String,
        override val timestamp: Instant,   // == startTime
        val sleepSummaryStart: Instant,
        val segmentType: String,           // "deep" | "light" | "rem" | "awake"
        val startTime: Instant,
        val durationSec: Int,
    ) : SensorRecord

    data class CombinedHealth(
        override val macAddress: String,
        override val timestamp: Instant,
        val heartRate: Int?,
        val spo2: Int?,
        val respiratoryRate: Int?,
        val hrv: Int?,
        val cvrr: Int?,
        val temperature: Float?,
        val steps: Int?,
    ) : SensorRecord

    data class Temperature(
        override val macAddress: String,
        override val timestamp: Instant,
        val temperatureC: Float,
        val mode: Int,
    ) : SensorRecord

    data class Sport(
        override val macAddress: String,
        override val timestamp: Instant,   // == startTime
        val startTime: Instant,
        val endTime: Instant,
        val steps: Int,
        val calories: Int,
        val distance: Int,
    ) : SensorRecord

    data class BloodPressure(
        override val macAddress: String,
        override val timestamp: Instant,
        val mode: Int,
        val heartRate: Int?,
    ) : SensorRecord
}
```

## Recorded trace format

`RecordedBleSource` reads JSONL fixtures from
`android/app/src/main/assets/traces/` (production replays for the
emulator) and `android/app/src/test/resources/traces/` (unit-test
fixtures).

One JSON object per line. Each line is one of:

```json
{"_event":"scan","timestamp":"2026-05-12T14:00:00Z","macs":["07:35:00:01:f7:26"]}
{"_event":"connect","timestamp":"2026-05-12T14:00:05Z","mac":"07:35:00:01:f7:26"}
{"_event":"record","type":"HeartRate","macAddress":"07:35:00:01:f7:26","timestamp":"2026-05-11T03:45:00Z","heartRate":54,"mode":0}
{"_event":"record","type":"SleepSummary","macAddress":"07:35:00:01:f7:26","timestamp":"2026-05-10T23:30:00Z","startTime":"2026-05-10T23:30:00Z","endTime":"2026-05-11T07:00:00Z","deepSleepSec":3900,"lightSleepSec":13800,"remSleepSec":4800,"wakeCount":2,"wakeDurationSec":300}
{"_event":"close","timestamp":"2026-05-12T14:02:30Z"}
```

Notes:

- `type` discriminator matches the `SensorRecord` subclass name.
- Pacing: records are emitted as fast as the consumer reads them. We do
  NOT preserve real-time gaps from the trace; tests that depend on
  pacing should mock the clock instead.
- Order: records emit in the order they appear in the file. Tests can
  rely on this for ordering assertions.

## Capturing a real trace (Slice 1.5)

Procedure (deferred until the Samsung app is running on the phone):

1. Enable Developer Options on the Samsung.
2. Turn on **Bluetooth HCI snoop log**.
3. Run a sync session in the Ouroboros app against the ring.
4. Pull the snoop log:
   ```
   adb pull /sdcard/btsnoop_hci.log
   ```
5. Run our (future) trace-conversion tool that consumes the snoop log,
   replays it through the same parser `RealBleSource` uses, and emits a
   JSONL trace.

The decoded JSONL is what `RecordedBleSource` consumes. We do not ship
raw HCI snoops -- they are large and contain timing metadata we do not
need.

## Test strategy notes

- **L1 (unit, no DB, no Android):** parser tests. Input: hand-crafted
  byte arrays mirroring YuCheng frames. Output: `SensorRecord` values.
  These run on the JVM, not on the device.
- **L2 (integration, dev DB):** an in-memory or Room-on-instrumented-test
  database receives a known trace via `RecordedBleSource` and we assert
  row counts and values.
- **L3 (e2e, phone):** `RealBleSource` against a paired ring; output
  must match a fresh `python sync_patient.py <MAC>` row-for-row within
  a 10-min capture window.

## Naming and package layout

```
android/app/src/main/kotlin/com/ouroboros/ring/
  ble/
    BleSource.kt         -- interface + BleSession + HistoryType
    SensorRecord.kt      -- sealed interface + subclasses
    RealBleSource.kt     -- Kable-backed implementation
    RecordedBleSource.kt -- JSONL replay
    protocol/
      DataUnpack.kt      -- port of decompiled/.../DataUnpack.java
      Crc16.kt           -- ported from ring_collector.crc16
      Frame.kt           -- frame builder
```

This file structure is the target for Slice 1. Translate this spec
directly when the Android Studio project is scaffolded.
