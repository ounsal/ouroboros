package com.ouroboros.ring.db

import androidx.room.Entity
import androidx.room.Index

/**
 * Local mirror of `ring.heart_rate`. Column names match the Postgres schema
 * so the REST sync (Slice 3) is a straight passthrough.
 */
@Entity(
    tableName = "heart_rate",
    primaryKeys = ["mac_address", "timestamp"],
    indices = [Index("timestamp")],
)
data class HeartRateEntity(
    val mac_address: String,
    val timestamp: Long,   // epoch millis (UTC)
    val heart_rate: Int,
    val mode: Int = 0,
)
