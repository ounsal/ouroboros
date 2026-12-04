package com.ouroboros.ring.health

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Loads the hc-intake/1 golden batch shared with the server tests. */
object Golden {
    const val RESOURCE = "hc/golden_batch.json"

    fun text(): String {
        val stream = Golden::class.java.classLoader!!.getResourceAsStream(RESOURCE)
            ?: error("missing test resource $RESOURCE")
        return stream.use { it.readBytes().decodeToString() }
    }

    fun tree(): JsonElement = Json.parseToJsonElement(text())

    /** Golden metadata: every fixture record carries the same one. */
    val META = HcMetadata(
        clientRecordId = null,
        clientRecordVersion = 0,
        recordingMethod = 0,
        device = HcMetaDevice(type = 0, manufacturer = null, model = null),
    )

    const val FITBIT = "com.fitbit.FitbitMobile"
    const val RINGCONN = "com.ringconn.app"
    const val LAST_MODIFIED = "2026-12-05T13:41:10.123Z"
    const val NY = -18000

    fun id(n: Int): String = "00000000-0000-4000-8000-" + n.toString().padStart(12, '0')
}
