package com.ouroboros.ring.db

import androidx.room.Entity
import androidx.room.Index

/**
 * Local mirrors of the rest of `ring.*` tables (HeartRateEntity has its
 * own file from Slice 1). Column names match Postgres so the Slice 3 REST
 * sync is a straight pass-through.
 *
 * All natural keys mirror the Python `ON CONFLICT (...) DO NOTHING`
 * deduplication; matching primary keys here make `insertAll(IGNORE)` do
 * the same job in Room.
 */

@Entity(
    tableName = "sleep_summary",
    primaryKeys = ["mac_address", "start_time"],
    indices = [Index("start_time")],
)
data class SleepSummaryEntity(
    val mac_address: String,
    val start_time: Long,
    val end_time: Long,
    val deep_sleep_sec: Int,
    val light_sleep_sec: Int,
    val rem_sleep_sec: Int,
    val wake_count: Int,
    val wake_duration_sec: Int,
)

@Entity(
    tableName = "sleep_segments",
    primaryKeys = ["mac_address", "start_time", "segment_type"],
    indices = [Index("sleep_summary_start"), Index("start_time")],
)
data class SleepSegmentEntity(
    val mac_address: String,
    val sleep_summary_start: Long,
    val segment_type: String,    // "deep" | "light" | "rem" | "awake" | "nap"
    val start_time: Long,
    val duration_sec: Int,
)

@Entity(
    tableName = "combined_health",
    primaryKeys = ["mac_address", "timestamp"],
    indices = [Index("timestamp")],
)
data class CombinedHealthEntity(
    val mac_address: String,
    val timestamp: Long,
    val heart_rate: Int? = null,
    val spo2: Int? = null,
    val respiratory_rate: Int? = null,
    val hrv: Int? = null,
    val cvrr: Int? = null,
    val temperature: Float? = null,
    val steps: Int? = null,
)

@Entity(
    tableName = "temperature",
    primaryKeys = ["mac_address", "timestamp"],
    indices = [Index("timestamp")],
)
data class TemperatureEntity(
    val mac_address: String,
    val timestamp: Long,
    val temperature_c: Float,
    val mode: Int = 0,
)

@Entity(
    tableName = "sport",
    primaryKeys = ["mac_address", "start_time"],
    indices = [Index("start_time")],
)
data class SportEntity(
    val mac_address: String,
    val start_time: Long,
    val end_time: Long,
    val steps: Int,
    val calories: Int,
    val distance: Int,
)

@Entity(
    tableName = "blood_pressure",
    primaryKeys = ["mac_address", "timestamp"],
    indices = [Index("timestamp")],
)
data class BloodPressureEntity(
    val mac_address: String,
    val timestamp: Long,
    val mode: Int,
    val heart_rate: Int? = null,
)

/**
 * Slice 5 -- the "context journal." Every time an anomaly is detected and
 * the user taps a context chip in the notification, we land a row here.
 * Over weeks, the (anomaly, tag) pairs form a personal causal map the
 * morning readout can cite.
 *
 *   anomaly_key       -- "Resting HR" / "HRV" / "Sleep duration" / ...
 *   anomaly_value     -- the measurement that triggered the notification
 *   anomaly_direction -- "above" | "below"
 *   context_tag       -- "stress" | "alcohol" | "exercise" | "food" |
 *                        "sick" | "other"
 *   free_text         -- reserved for a future "tap to type" surface
 */
@Entity(
    tableName = "context_journal",
    primaryKeys = ["anomaly_at", "anomaly_key"],
    indices = [Index("anomaly_at")],
)
data class ContextEntryEntity(
    val anomaly_at: Long,         // epoch ms the anomaly was flagged
    val anomaly_key: String,
    val anomaly_value: Float,
    val anomaly_direction: String,
    val context_tag: String,
    val free_text: String? = null,
    val logged_at: Long = System.currentTimeMillis(),
)

/**
 * Slice 7c -- per-day notification fired log. One row per (local-day
 * midnight, metric) we've already surfaced. Prevents the 5-min sync
 * loop from re-firing the same anomaly notification dozens of times
 * per day; the chip-context journal alone is not enough to dedup
 * because we don't write to it until the user actually taps a chip.
 */
@Entity(
    tableName = "anomaly_fired",
    primaryKeys = ["day_bucket", "metric"],
    indices = [Index("day_bucket")],
)
data class AnomalyFiredEntity(
    val day_bucket: Long,         // epoch ms of local midnight of the day fired
    val metric: String,
    val fired_at: Long,           // epoch ms wall-clock when fired
    val severity: String,         // "notable" | "extreme"
)

/**
 * Slice 6b -- one row per guided practice session (breathing, squats).
 * Pre/post HR + HRV are snapshots from the latest combined_health row at
 * session start and end; if no fresh sync happened around the session,
 * pre and post will be equal and that's fine.
 */
@Entity(
    tableName = "wellbeing_session",
    primaryKeys = ["start_time", "kind"],
    indices = [Index("start_time")],
)
data class WellbeingSessionEntity(
    val start_time: Long,
    val kind: String,             // "breathing" | "squats"
    val duration_sec: Int,
    val pre_hr: Int? = null,
    val post_hr: Int? = null,
    val pre_hrv: Int? = null,
    val post_hrv: Int? = null,
    val completed: Boolean,
    val notes: String? = null,
)

/**
 * Slice 6c -- voice journal raw transcripts. Every voice entry lands here
 * verbatim before any structured extraction; the typed tables below
 * reference this row by `created_at` so a noisy parse can always be
 * traced back to the user's actual words.
 */
@Entity(
    tableName = "journal_entry",
    primaryKeys = ["created_at"],
    indices = [Index("created_at"), Index("kind")],
)
data class JournalEntryEntity(
    val created_at: Long,
    val kind: String,             // "free_journal" | "onboarding" | "meal" | "lab" | "wellbeing"
    val raw_transcript: String,
    val parsed: Boolean,          // true if at least one structured row was extracted
    val parser_notes: String? = null,
)

/**
 * Slice 6c -- self-reported wellbeing snapshots from voice journals.
 * Mood is a controlled vocabulary; energy/stress are 1..5 if extractable.
 * source_journal_at links back to the originating raw transcript.
 */
@Entity(
    tableName = "wellbeing_log",
    primaryKeys = ["logged_at"],
    indices = [Index("logged_at")],
)
data class WellbeingLogEntity(
    val logged_at: Long,
    val source_journal_at: Long? = null,
    val mood: String? = null,                    // "great" | "good" | "okay" | "low" | "stressed" | "bad"
    val energy: Int? = null,                     // 1..5
    val sleep_quality_self_report: String? = null,
    val stress: Int? = null,                     // 1..5
    val notes: String? = null,
)

@Entity(
    tableName = "food_log",
    primaryKeys = ["logged_at"],
    indices = [Index("logged_at")],
)
data class FoodLogEntity(
    val logged_at: Long,
    val source_journal_at: Long? = null,
    val meal_type: String? = null,               // "breakfast" | "lunch" | "dinner" | "snack" | null
    val items: String,                           // free-form item text; not normalized v1
    val est_calories: Int? = null,
    val notes: String? = null,
)

@Entity(
    tableName = "lab_result",
    primaryKeys = ["test_name", "collected_at"],
    indices = [Index("test_name"), Index("collected_at")],
)
data class LabResultEntity(
    val test_name: String,                       // canonical: "ldl" | "hdl" | "glucose" | "hba1c" | "tsh" | ...
    val collected_at: Long,                      // epoch ms; "now" if user didn't specify a date
    val source_journal_at: Long? = null,
    val value: Float,
    val unit: String,
    val ref_range: String? = null,
    val notes: String? = null,
)

/**
 * Slice 6c -- single-row baseline profile from onboarding. id is fixed at
 * 1 so upserts always replace the same row; subsequent voice entries that
 * mention demographics (e.g. weight change) overwrite their fields.
 */
@Entity(
    tableName = "baseline_profile",
    primaryKeys = ["id"],
)
data class BaselineProfileEntity(
    val id: Int = 1,
    val updated_at: Long,
    val age: Int? = null,
    val sex: String? = null,                     // "male" | "female" | "other"
    val height_cm: Int? = null,
    val weight_kg: Float? = null,
    val conditions: String? = null,
    val medications: String? = null,
    val sleep_schedule: String? = null,
    val exercise_habits: String? = null,
    val alcohol_caffeine: String? = null,
    val goals: String? = null,
    val known_labs: String? = null,
)
