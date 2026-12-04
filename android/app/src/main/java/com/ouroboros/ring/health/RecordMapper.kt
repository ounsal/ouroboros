package com.ouroboros.ring.health

import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.ZoneOffset
import kotlin.reflect.KClass

/** Health Connect record to contract DTO, one function per type. */
object RecordMapper {

    fun recordClass(type: HcType): KClass<out Record> = when (type) {
        HcType.STEPS -> StepsRecord::class
        HcType.DISTANCE -> DistanceRecord::class
        HcType.EXERCISE_SESSION -> ExerciseSessionRecord::class
        HcType.SLEEP_SESSION -> SleepSessionRecord::class
        HcType.HEART_RATE -> HeartRateRecord::class
        HcType.RESTING_HEART_RATE -> RestingHeartRateRecord::class
        HcType.HEART_RATE_VARIABILITY_RMSSD -> HeartRateVariabilityRmssdRecord::class
        HcType.OXYGEN_SATURATION -> OxygenSaturationRecord::class
        HcType.WEIGHT -> WeightRecord::class
        HcType.BODY_FAT -> BodyFatRecord::class
    }

    /** Maps any supported record; returns null for a type we do not read. */
    fun map(record: Record): HcRecord? = when (record) {
        is StepsRecord -> steps(record)
        is DistanceRecord -> distance(record)
        is ExerciseSessionRecord -> exercise(record)
        is SleepSessionRecord -> sleep(record)
        is HeartRateRecord -> heartRate(record)
        is RestingHeartRateRecord -> restingHeartRate(record)
        is HeartRateVariabilityRmssdRecord -> hrv(record)
        is OxygenSaturationRecord -> oxygenSaturation(record)
        is WeightRecord -> weight(record)
        is BodyFatRecord -> bodyFat(record)
        else -> null
    }

    fun steps(r: StepsRecord): HcRecord = interval(
        HcType.STEPS, r.metadata, r.startTime, r.endTime, r.startZoneOffset, r.endZoneOffset,
        HcPayload.steps(StepsPayload(count = r.count, metadata = meta(r.metadata))),
    )

    fun distance(r: DistanceRecord): HcRecord = interval(
        HcType.DISTANCE, r.metadata, r.startTime, r.endTime, r.startZoneOffset, r.endZoneOffset,
        HcPayload.distance(DistancePayload(meters = r.distance.inMeters, metadata = meta(r.metadata))),
    )

    fun exercise(r: ExerciseSessionRecord): HcRecord = interval(
        HcType.EXERCISE_SESSION, r.metadata, r.startTime, r.endTime, r.startZoneOffset, r.endZoneOffset,
        HcPayload.exercise(
            ExercisePayload(
                exerciseType = r.exerciseType,
                title = r.title,
                notes = r.notes,
                segments = r.segments.map {
                    ExerciseSegmentDto(
                        start = HcTime.format(it.startTime),
                        end = HcTime.format(it.endTime),
                        segmentType = it.segmentType,
                        repetitions = it.repetitions,
                    )
                },
                laps = r.laps.map {
                    ExerciseLapDto(
                        start = HcTime.format(it.startTime),
                        end = HcTime.format(it.endTime),
                        lengthM = it.length?.inMeters,
                    )
                },
                metadata = meta(r.metadata),
            ),
        ),
    )

    fun sleep(r: SleepSessionRecord): HcRecord = interval(
        HcType.SLEEP_SESSION, r.metadata, r.startTime, r.endTime, r.startZoneOffset, r.endZoneOffset,
        HcPayload.sleep(
            SleepPayload(
                title = r.title,
                notes = r.notes,
                stages = r.stages.map {
                    SleepStageDto(
                        start = HcTime.format(it.startTime),
                        end = HcTime.format(it.endTime),
                        stageCode = it.stage,
                        stage = HcSleepStages.name(it.stage),
                    )
                },
                metadata = meta(r.metadata),
            ),
        ),
    )

    fun heartRate(r: HeartRateRecord): HcRecord = interval(
        HcType.HEART_RATE, r.metadata, r.startTime, r.endTime, r.startZoneOffset, r.endZoneOffset,
        HcPayload.heartRate(
            HeartRatePayload(
                samples = r.samples.map { HrSample(time = HcTime.format(it.time), bpm = it.beatsPerMinute) },
                metadata = meta(r.metadata),
            ),
        ),
    )

    fun restingHeartRate(r: RestingHeartRateRecord): HcRecord = instant(
        HcType.RESTING_HEART_RATE, r.metadata, r.time, r.zoneOffset,
        HcPayload.bpm(BpmPayload(bpm = r.beatsPerMinute, metadata = meta(r.metadata))),
    )

    fun hrv(r: HeartRateVariabilityRmssdRecord): HcRecord = instant(
        HcType.HEART_RATE_VARIABILITY_RMSSD, r.metadata, r.time, r.zoneOffset,
        HcPayload.hrv(HrvPayload(rmssdMs = r.heartRateVariabilityMillis, metadata = meta(r.metadata))),
    )

    fun oxygenSaturation(r: OxygenSaturationRecord): HcRecord = instant(
        HcType.OXYGEN_SATURATION, r.metadata, r.time, r.zoneOffset,
        HcPayload.percent(PercentPayload(percent = r.percentage.value, metadata = meta(r.metadata))),
    )

    fun weight(r: WeightRecord): HcRecord = instant(
        HcType.WEIGHT, r.metadata, r.time, r.zoneOffset,
        HcPayload.weight(WeightPayload(kg = r.weight.inKilograms, metadata = meta(r.metadata))),
    )

    fun bodyFat(r: BodyFatRecord): HcRecord = instant(
        HcType.BODY_FAT, r.metadata, r.time, r.zoneOffset,
        HcPayload.percent(PercentPayload(percent = r.percentage.value, metadata = meta(r.metadata))),
    )

    fun meta(m: Metadata): HcMetadata {
        val d = m.device
        return HcMetadata(
            clientRecordId = m.clientRecordId,
            clientRecordVersion = m.clientRecordVersion,
            recordingMethod = m.recordingMethod,
            device = HcMetaDevice(type = d?.type ?: 0, manufacturer = d?.manufacturer, model = d?.model),
        )
    }

    private fun interval(
        type: HcType,
        m: Metadata,
        start: Instant,
        end: Instant,
        startOffset: ZoneOffset?,
        endOffset: ZoneOffset?,
        payload: JsonObject,
    ): HcRecord = HcRecord(
        recordId = m.id,
        type = type.wire,
        origin = m.dataOrigin.packageName,
        lastModified = HcTime.format(m.lastModifiedTime),
        start = HcTime.format(start),
        end = HcTime.format(end),
        startZoneOffsetS = startOffset?.totalSeconds,
        endZoneOffsetS = endOffset?.totalSeconds,
        record = payload,
    )

    /** Instant records: start equals end, both offsets carry the record offset. */
    private fun instant(
        type: HcType,
        m: Metadata,
        time: Instant,
        offset: ZoneOffset?,
        payload: JsonObject,
    ): HcRecord = interval(type, m, time, time, offset, offset, payload)
}
