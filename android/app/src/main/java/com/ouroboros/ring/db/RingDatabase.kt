package com.ouroboros.ring.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        HeartRateEntity::class,
        SleepSummaryEntity::class,
        SleepSegmentEntity::class,
        CombinedHealthEntity::class,
        TemperatureEntity::class,
        SportEntity::class,
        BloodPressureEntity::class,
        ContextEntryEntity::class,
        WellbeingSessionEntity::class,
        JournalEntryEntity::class,
        WellbeingLogEntity::class,
        FoodLogEntity::class,
        LabResultEntity::class,
        BaselineProfileEntity::class,
        AnomalyFiredEntity::class,
    ],
    version = 6,
    exportSchema = false,
)
abstract class RingDatabase : RoomDatabase() {
    abstract fun heartRateDao(): HeartRateDao
    abstract fun sleepSummaryDao(): SleepSummaryDao
    abstract fun sleepSegmentDao(): SleepSegmentDao
    abstract fun combinedHealthDao(): CombinedHealthDao
    abstract fun temperatureDao(): TemperatureDao
    abstract fun sportDao(): SportDao
    abstract fun bloodPressureDao(): BloodPressureDao
    abstract fun contextEntryDao(): ContextEntryDao
    abstract fun wellbeingSessionDao(): WellbeingSessionDao
    abstract fun journalEntryDao(): JournalEntryDao
    abstract fun wellbeingLogDao(): WellbeingLogDao
    abstract fun foodLogDao(): FoodLogDao
    abstract fun labResultDao(): LabResultDao
    abstract fun baselineProfileDao(): BaselineProfileDao
    abstract fun anomalyFiredDao(): AnomalyFiredDao

    companion object {
        @Volatile private var instance: RingDatabase? = null

        fun get(context: Context): RingDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    RingDatabase::class.java,
                    "ring.db",
                )
                    // Slice 2 added six tables to the v1 schema. The local DB is
                    // a regeneratable cache (truth is on the GPU Postgres after
                    // Slice 3, the recorded trace before that), so a
                    // destructive migration is fine until we ship a real user.
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}
