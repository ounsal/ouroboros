package com.ouroboros.ring.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SleepSummaryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<SleepSummaryEntity>): List<Long>

    @Query("SELECT * FROM sleep_summary ORDER BY start_time DESC LIMIT 1")
    fun observeLatest(): Flow<SleepSummaryEntity?>

    @Query("SELECT * FROM sleep_summary ORDER BY start_time DESC LIMIT :limit")
    suspend fun recent(limit: Int = 30): List<SleepSummaryEntity>

    @Query("SELECT MAX(start_time) FROM sleep_summary")
    suspend fun maxStartTime(): Long?

    @Query("SELECT COUNT(*) FROM sleep_summary")
    suspend fun count(): Int
}

@Dao
interface SleepSegmentDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<SleepSegmentEntity>): List<Long>

    @Query("SELECT COUNT(*) FROM sleep_segments")
    suspend fun count(): Int
}

@Dao
interface CombinedHealthDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<CombinedHealthEntity>): List<Long>

    @Query("SELECT * FROM combined_health ORDER BY timestamp DESC LIMIT 1")
    fun observeLatest(): Flow<CombinedHealthEntity?>

    @Query("SELECT * FROM combined_health WHERE timestamp >= :since ORDER BY timestamp")
    suspend fun since(since: Long): List<CombinedHealthEntity>

    @Query("SELECT MAX(timestamp) FROM combined_health")
    suspend fun maxTimestamp(): Long?

    @Query("SELECT COUNT(*) FROM combined_health")
    suspend fun count(): Int
}

@Dao
interface TemperatureDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<TemperatureEntity>): List<Long>

    @Query("SELECT COUNT(*) FROM temperature")
    suspend fun count(): Int
}

@Dao
interface SportDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<SportEntity>): List<Long>

    @Query("SELECT * FROM sport WHERE start_time >= :since ORDER BY start_time")
    suspend fun since(since: Long): List<SportEntity>

    @Query("SELECT IFNULL(SUM(steps), 0) FROM sport WHERE start_time >= :since")
    fun observeStepsSince(since: Long): Flow<Int>

    @Query("SELECT COUNT(*) FROM sport")
    suspend fun count(): Int
}

@Dao
interface BloodPressureDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<BloodPressureEntity>): List<Long>

    @Query("SELECT COUNT(*) FROM blood_pressure")
    suspend fun count(): Int
}

@Dao
interface WellbeingSessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: WellbeingSessionEntity): Long

    @Query("SELECT * FROM wellbeing_session ORDER BY start_time DESC LIMIT :limit")
    suspend fun recent(limit: Int = 30): List<WellbeingSessionEntity>

    @Query("SELECT COUNT(*) FROM wellbeing_session")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM wellbeing_session WHERE start_time >= :since")
    suspend fun countSince(since: Long): Int
}

@Dao
interface JournalEntryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: JournalEntryEntity): Long

    @Query("SELECT * FROM journal_entry ORDER BY created_at DESC LIMIT :limit")
    suspend fun recent(limit: Int = 30): List<JournalEntryEntity>

    @Query("SELECT COUNT(*) FROM journal_entry")
    suspend fun count(): Int
}

@Dao
interface WellbeingLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: WellbeingLogEntity): Long

    @Query("SELECT * FROM wellbeing_log ORDER BY logged_at DESC LIMIT :limit")
    suspend fun recent(limit: Int = 30): List<WellbeingLogEntity>

    @Query("SELECT COUNT(*) FROM wellbeing_log")
    suspend fun count(): Int
}

@Dao
interface FoodLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: FoodLogEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<FoodLogEntity>): List<Long>

    @Query("SELECT * FROM food_log ORDER BY logged_at DESC LIMIT :limit")
    suspend fun recent(limit: Int = 30): List<FoodLogEntity>

    @Query("SELECT COUNT(*) FROM food_log")
    suspend fun count(): Int
}

@Dao
interface LabResultDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<LabResultEntity>): List<Long>

    @Query("SELECT * FROM lab_result ORDER BY collected_at DESC LIMIT :limit")
    suspend fun recent(limit: Int = 30): List<LabResultEntity>

    @Query("SELECT COUNT(*) FROM lab_result")
    suspend fun count(): Int
}

@Dao
interface BaselineProfileDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: BaselineProfileEntity): Long

    @Query("SELECT * FROM baseline_profile WHERE id = 1 LIMIT 1")
    suspend fun get(): BaselineProfileEntity?
}

@Dao
interface ContextEntryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: ContextEntryEntity): Long

    @Query("SELECT * FROM context_journal ORDER BY anomaly_at DESC LIMIT :limit")
    suspend fun recent(limit: Int = 20): List<ContextEntryEntity>

    @Query("SELECT * FROM context_journal WHERE anomaly_at >= :since ORDER BY anomaly_at DESC")
    suspend fun since(since: Long): List<ContextEntryEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM context_journal WHERE anomaly_at = :at AND anomaly_key = :key)")
    suspend fun exists(at: Long, key: String): Boolean

    @Query("SELECT COUNT(*) FROM context_journal")
    suspend fun count(): Int
}

@Dao
interface AnomalyFiredDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: AnomalyFiredEntity): Long

    @Query("SELECT EXISTS(SELECT 1 FROM anomaly_fired WHERE day_bucket = :day AND metric = :metric)")
    suspend fun firedOnDay(day: Long, metric: String): Boolean

    @Query("DELETE FROM anomaly_fired WHERE day_bucket < :before")
    suspend fun pruneOlderThan(before: Long): Int
}
