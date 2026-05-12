package com.ouroboros.ring.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [HeartRateEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class RingDatabase : RoomDatabase() {
    abstract fun heartRateDao(): HeartRateDao

    companion object {
        @Volatile private var instance: RingDatabase? = null

        fun get(context: Context): RingDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    RingDatabase::class.java,
                    "ring.db",
                ).build().also { instance = it }
            }
    }
}
