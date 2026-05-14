package com.ouroboros.ring.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface HeartRateDao {

    /**
     * Upsert by natural key. Matches the Postgres `ON CONFLICT (mac, ts) DO NOTHING`
     * semantics used by the Python pipeline.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<HeartRateEntity>): List<Long>

    @Query("SELECT * FROM heart_rate ORDER BY timestamp DESC LIMIT 1")
    fun observeLatest(): Flow<HeartRateEntity?>

    @Query("SELECT COUNT(*) FROM heart_rate")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM heart_rate WHERE mac_address = :mac")
    suspend fun countForMac(mac: String): Int

    @Query("SELECT * FROM heart_rate WHERE timestamp >= :since ORDER BY timestamp")
    suspend fun since(since: Long): List<HeartRateEntity>

    @Query("SELECT MAX(timestamp) FROM heart_rate")
    suspend fun maxTimestamp(): Long?
}
