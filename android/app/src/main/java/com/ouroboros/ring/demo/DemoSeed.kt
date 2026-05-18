package com.ouroboros.ring.demo

import android.content.Context
import com.ouroboros.ring.db.BaselineProfileEntity
import com.ouroboros.ring.db.CombinedHealthEntity
import com.ouroboros.ring.db.ContextEntryEntity
import com.ouroboros.ring.db.FoodLogEntity
import com.ouroboros.ring.db.HeartRateEntity
import com.ouroboros.ring.db.JournalEntryEntity
import com.ouroboros.ring.db.LabResultEntity
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.db.SleepSegmentEntity
import com.ouroboros.ring.db.SleepSummaryEntity
import com.ouroboros.ring.db.SportEntity
import com.ouroboros.ring.db.WellbeingLogEntity
import com.ouroboros.ring.db.WellbeingSessionEntity
import com.ouroboros.ring.notif.fireFreshAnomalies
import com.ouroboros.ring.prefs.RingPreferences
import com.ouroboros.ring.readout.StatsCache
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * No-ring evaluation path. Drops a deterministic 14-day history for a
 * synthetic "Alex Kim" profile into Room and pre-pairs the app, so the
 * whole product surface (Today readout, Patterns, Talk history, Settings
 * profile, Take-a-moment recent sessions) is showcase-ready in one tap.
 *
 * Reached only from PairingScreen's "Try demo" affordance; production
 * users on a real ring never hit this code.
 */
object DemoSeed {

    const val DEMO_MAC = "DE:M0:A1:EE:00:01"
    const val DEMO_NAME = "Alex's Ring"

    private const val DAY_MS = 24L * 3600 * 1000
    private const val HOUR_MS = 3600L * 1000

    suspend fun seed(context: Context) {
        val db = RingDatabase.get(context)
        val prefs = RingPreferences(context)

        // Anchor to the most recent top-of-hour so re-runs within the same
        // hour are idempotent against the IGNORE conflict strategy.
        val now = System.currentTimeMillis()
        val anchor = now - (now % HOUR_MS)
        val rng = Random(0xA1E70F0FL)  // deterministic personality

        seedHeartRate(db, anchor, rng)
        seedSleep(db, anchor)
        seedCombined(db, anchor, rng)
        seedSport(db, anchor, rng)
        seedWellbeingSessions(db, anchor)
        seedJournalAndDerived(db, anchor)
        seedContextJournal(db, anchor)
        seedBaselineProfile(db, anchor)

        prefs.setPaired(DEMO_MAC, DEMO_NAME)
        prefs.setOnboarded(true)
        prefs.setSpeakWarnings(true)

        // Bust the readout cache so the next Tell-me / Show-me tap picks
        // up the seeded data instead of an empty pre-seed snapshot.
        StatsCache.invalidate()

        // Fire one anomaly notification off the freshly seeded data so the
        // video can capture the chip-tag flow without an adb hack. No-ops
        // silently if POST_NOTIFICATIONS hasn't been granted yet (the
        // pairing screen will have asked for it on the BLE perm pass).
        runCatching { fireFreshAnomalies(context, db, speakWarnings = false) }
    }

    /**
     * 14 days of HR samples, roughly 1/hour while awake plus a handful
     * overnight. Diurnal sine drives the mean; a small noise term keeps
     * adjacent samples from looking robotic. The last 24h sits a few bpm
     * above Alex's 7-day median so the readout has something to remark on
     * without crossing into "go to a doctor" territory.
     */
    private suspend fun seedHeartRate(db: RingDatabase, anchor: Long, rng: Random) {
        val rows = mutableListOf<HeartRateEntity>()
        val baseRhr = 64
        for (day in 13 downTo 0) {
            val dayStart = anchor - day * DAY_MS
            // Wake at ~07:30, sleep at ~23:30 local. We approximate by hour-of-day.
            for (hour in 0..23) {
                val ts = dayStart + hour * HOUR_MS + rng.nextLong(0, HOUR_MS)
                val asleep = hour < 7 || hour >= 23
                val diurnal = if (asleep) {
                    baseRhr - 8 + sin((hour / 24.0) * 2 * PI) * 3
                } else {
                    baseRhr + 8 + sin(((hour - 6) / 24.0) * 2 * PI) * 6
                }
                // Stress spike around 2pm on day -2 (yesterday-ish).
                val stressBump = if (day == 2 && hour in 13..15) 18.0 else 0.0
                // Lingering elevation in the last 24h (today's reading).
                val recencyBump = if (day == 0 && !asleep) 4.0 else 0.0
                val hr = (diurnal + stressBump + recencyBump + rng.nextDouble(-3.0, 3.0))
                    .toInt().coerceIn(45, 140)
                rows += HeartRateEntity(
                    mac_address = DEMO_MAC,
                    timestamp = ts,
                    heart_rate = hr,
                )
            }
        }
        db.heartRateDao().insertAll(rows)
    }

    /**
     * 7 nights of sleep_summary plus matching segments. One genuinely short
     * night (day -3, ~4h 50m) gives the readout a real comparison point.
     */
    private suspend fun seedSleep(db: RingDatabase, anchor: Long) {
        val summaries = mutableListOf<SleepSummaryEntity>()
        val segments = mutableListOf<SleepSegmentEntity>()

        val nights = listOf(
            7 to Night(420, 95, 80, 1),
            6 to Night(395, 80, 75, 2),
            5 to Night(440, 110, 90, 0),
            4 to Night(290, 50, 55, 3),   // short night
            3 to Night(415, 90, 82, 1),
            2 to Night(400, 85, 78, 1),
            1 to Night(372, 78, 70, 2),   // "last night"
        )

        for ((daysAgo, t) in nights) {
            val (totalMin, deepMin, remMin, wakeCount) = t
            val nightStart = (anchor - daysAgo * DAY_MS) - (anchor % DAY_MS) + (23L * HOUR_MS)
            val nightEnd = nightStart + totalMin.toLong() * 60_000
            val deepSec = deepMin * 60
            val remSec = remMin * 60
            val lightSec = (totalMin * 60) - deepSec - remSec - 5 * 60
            val wakeSec = 5 * 60 + wakeCount * 4 * 60

            summaries += SleepSummaryEntity(
                mac_address = DEMO_MAC,
                start_time = nightStart,
                end_time = nightEnd,
                deep_sleep_sec = deepSec,
                light_sleep_sec = lightSec.coerceAtLeast(0),
                rem_sleep_sec = remSec,
                wake_count = wakeCount,
                wake_duration_sec = wakeSec,
            )

            // Five segments per night: light -> deep -> light -> rem -> light.
            val segLen = (totalMin / 5).toLong() * 60_000
            val order = listOf("light", "deep", "light", "rem", "light")
            for ((i, kind) in order.withIndex()) {
                segments += SleepSegmentEntity(
                    mac_address = DEMO_MAC,
                    sleep_summary_start = nightStart,
                    segment_type = kind,
                    start_time = nightStart + i * segLen,
                    duration_sec = (segLen / 1000).toInt(),
                )
            }
        }
        db.sleepSummaryDao().insertAll(summaries)
        db.sleepSegmentDao().insertAll(segments)
    }

    /**
     * combined_health rows carry HRV, SpO2, respiratory rate. Last 24h
     * shows a modest HRV dip below Alex's 7-day median -- enough to fire
     * a "notable" anomaly and seed a real-feeling readout.
     */
    private suspend fun seedCombined(db: RingDatabase, anchor: Long, rng: Random) {
        val rows = mutableListOf<CombinedHealthEntity>()
        for (day in 13 downTo 0) {
            val dayStart = anchor - day * DAY_MS
            // ~14 samples/day, biased toward sleep + early morning.
            val sampleHours = listOf(1, 3, 5, 6, 8, 10, 12, 14, 16, 18, 20, 22)
            for (hour in sampleHours) {
                val ts = dayStart + hour * HOUR_MS + rng.nextLong(0, HOUR_MS / 2)
                val baseHrv = if (day < 2) 38 else 48          // recent dip
                val hrv = (baseHrv + rng.nextInt(-4, 5)).coerceIn(28, 65)
                val spo2 = if (day == 4 && hour in 1..5) 93 else 97 - rng.nextInt(0, 2)
                val resp = 15 + rng.nextInt(-1, 3)
                val hr = 60 + rng.nextInt(0, 16) + if (hour in 22..23 || hour in 0..6) -8 else 0
                rows += CombinedHealthEntity(
                    mac_address = DEMO_MAC,
                    timestamp = ts,
                    heart_rate = hr,
                    spo2 = spo2,
                    respiratory_rate = resp,
                    hrv = hrv,
                    cvrr = null,
                    temperature = null,   // demo ring has no thermistor, like R99
                    steps = null,
                )
            }
        }
        db.combinedHealthDao().insertAll(rows)
    }

    /**
     * Step counts. Sedentary baseline, with one day showing an evening walk.
     */
    private suspend fun seedSport(db: RingDatabase, anchor: Long, rng: Random) {
        val rows = mutableListOf<SportEntity>()
        for (day in 13 downTo 0) {
            val dayStart = anchor - day * DAY_MS
            val dailyTotal = when (day) {
                6 -> 8800     // longer walk
                3 -> 6200
                0 -> 2400     // today, only commute
                else -> rng.nextInt(3000, 5200)
            }
            // Single aggregated row per day -- enough for stepsToday math.
            val start = dayStart + 8 * HOUR_MS
            rows += SportEntity(
                mac_address = DEMO_MAC,
                start_time = start,
                end_time = start + 12 * HOUR_MS,
                steps = dailyTotal,
                calories = dailyTotal / 22,
                distance = dailyTotal * 75 / 100,
            )
        }
        db.sportDao().insertAll(rows)
    }

    /**
     * Three "Take a moment" sessions so Patterns has recent moments to
     * surface: two breathing, one squats.
     */
    private suspend fun seedWellbeingSessions(db: RingDatabase, anchor: Long) {
        val dao = db.wellbeingSessionDao()
        dao.upsert(WellbeingSessionEntity(
            start_time = anchor - 5 * DAY_MS - 2 * HOUR_MS,
            kind = "breathing",
            duration_sec = 180,
            pre_hr = 78, post_hr = 68,
            pre_hrv = 41, post_hrv = 49,
            completed = true,
        ))
        dao.upsert(WellbeingSessionEntity(
            start_time = anchor - 2 * DAY_MS - 5 * HOUR_MS,
            kind = "squats",
            duration_sec = 120,
            pre_hr = 70, post_hr = 95,
            pre_hrv = 44, post_hrv = 38,
            completed = true,
        ))
        dao.upsert(WellbeingSessionEntity(
            start_time = anchor - 6 * HOUR_MS,
            kind = "breathing",
            duration_sec = 180,
            pre_hr = 74, post_hr = 64,
            pre_hrv = 36, post_hrv = 45,
            completed = true,
        ))
    }

    /**
     * Voice journal raw entries + their typed derivatives. These power the
     * Talk tab's "recent transcripts" list and the Patterns "recent
     * moments" / food / labs surfaces.
     */
    private suspend fun seedJournalAndDerived(db: RingDatabase, anchor: Long) {
        val journals = listOf(
            JournalEntryEntity(
                created_at = anchor - 12 * DAY_MS,
                kind = "onboarding",
                raw_transcript = "I'm Alex, 42, male, 175 centimeters, 78 kilos. " +
                    "I don't really exercise. I want to sleep better and stop snacking at night.",
                parsed = true,
            ),
            JournalEntryEntity(
                created_at = anchor - 7 * DAY_MS - 3 * HOUR_MS,
                kind = "lab",
                raw_transcript = "Got my labs back. LDL 140, HDL 48, glucose 102, " +
                    "HbA1c 5.7. Doctor said borderline.",
                parsed = true,
            ),
            JournalEntryEntity(
                created_at = anchor - 4 * DAY_MS - 4 * HOUR_MS,
                kind = "meal",
                raw_transcript = "Dinner was lasagna and two glasses of wine.",
                parsed = true,
            ),
            JournalEntryEntity(
                created_at = anchor - 3 * DAY_MS - 9 * HOUR_MS,
                kind = "free_journal",
                raw_transcript = "Slept terribly. Maybe four and a half hours. " +
                    "Project deadline tomorrow.",
                parsed = true,
            ),
            JournalEntryEntity(
                created_at = anchor - 2 * DAY_MS - 6 * HOUR_MS,
                kind = "wellbeing",
                raw_transcript = "Feeling stressed today. Energy is a 2.",
                parsed = true,
            ),
            JournalEntryEntity(
                created_at = anchor - 1 * DAY_MS - 4 * HOUR_MS,
                kind = "meal",
                raw_transcript = "Lunch: chicken bowl with rice and a coke.",
                parsed = true,
            ),
            JournalEntryEntity(
                created_at = anchor - 3 * HOUR_MS,
                kind = "free_journal",
                raw_transcript = "Took a short walk after lunch. Feeling okay.",
                parsed = true,
            ),
        )
        for (j in journals) db.journalEntryDao().upsert(j)

        // Derived rows.
        db.labResultDao().insertAll(listOf(
            LabResultEntity(test_name = "ldl", collected_at = anchor - 7 * DAY_MS, value = 140f, unit = "mg/dL",
                source_journal_at = journals[1].created_at),
            LabResultEntity(test_name = "hdl", collected_at = anchor - 7 * DAY_MS, value = 48f, unit = "mg/dL",
                source_journal_at = journals[1].created_at),
            LabResultEntity(test_name = "glucose", collected_at = anchor - 7 * DAY_MS, value = 102f, unit = "mg/dL",
                source_journal_at = journals[1].created_at),
            LabResultEntity(test_name = "hba1c", collected_at = anchor - 7 * DAY_MS, value = 5.7f, unit = "%",
                source_journal_at = journals[1].created_at),
        ))
        db.foodLogDao().insertAll(listOf(
            FoodLogEntity(
                logged_at = journals[2].created_at,
                source_journal_at = journals[2].created_at,
                meal_type = "dinner",
                items = "lasagna and two glasses of wine",
            ),
            FoodLogEntity(
                logged_at = journals[5].created_at,
                source_journal_at = journals[5].created_at,
                meal_type = "lunch",
                items = "chicken bowl with rice and a coke",
            ),
        ))
        db.wellbeingLogDao().upsert(WellbeingLogEntity(
            logged_at = journals[4].created_at,
            source_journal_at = journals[4].created_at,
            mood = "stressed",
            energy = 2,
            notes = null,
        ))
        db.wellbeingLogDao().upsert(WellbeingLogEntity(
            logged_at = journals[6].created_at,
            source_journal_at = journals[6].created_at,
            mood = "okay",
            notes = null,
        ))
    }

    /**
     * The personal causal map. Three tagged anomalies the readout can cite
     * ("4 days ago you tagged a similar HRV dip as alcohol").
     */
    private suspend fun seedContextJournal(db: RingDatabase, anchor: Long) {
        val dao = db.contextEntryDao()
        dao.upsert(ContextEntryEntity(
            anomaly_at = anchor - 4 * DAY_MS - 8 * HOUR_MS,
            anomaly_key = "HRV",
            anomaly_value = 32f,
            anomaly_direction = "below",
            context_tag = "alcohol",
            logged_at = anchor - 4 * DAY_MS - 7 * HOUR_MS,
        ))
        dao.upsert(ContextEntryEntity(
            anomaly_at = anchor - 2 * DAY_MS - 4 * HOUR_MS,
            anomaly_key = "Resting HR",
            anomaly_value = 82f,
            anomaly_direction = "above",
            context_tag = "stress",
            logged_at = anchor - 2 * DAY_MS - 3 * HOUR_MS,
        ))
        dao.upsert(ContextEntryEntity(
            anomaly_at = anchor - 6 * DAY_MS - 10 * HOUR_MS,
            anomaly_key = "Sleep duration",
            anomaly_value = 290f * 60,   // seconds
            anomaly_direction = "below",
            context_tag = "stress",
            logged_at = anchor - 6 * DAY_MS - 9 * HOUR_MS,
        ))
    }

    private suspend fun seedBaselineProfile(db: RingDatabase, anchor: Long) {
        db.baselineProfileDao().upsert(BaselineProfileEntity(
            id = 1,
            updated_at = anchor,
            age = 42,
            sex = "male",
            height_cm = 175,
            weight_kg = 78f,
            conditions = "borderline high cholesterol, borderline glucose",
            medications = null,
            sleep_schedule = "bed around 11pm, up around 7am",
            exercise_habits = "mostly sedentary, occasional walks",
            alcohol_caffeine = "2 coffees a day, 3-4 drinks a week",
            goals = "sleep better, less stress eating",
            known_labs = "LDL 140, HDL 48, glucose 102, HbA1c 5.7",
        ))
    }

    private data class Night(val totalMin: Int, val deepMin: Int, val remMin: Int, val wakeCount: Int)
}
