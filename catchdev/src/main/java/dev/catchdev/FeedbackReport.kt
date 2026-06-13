package dev.catchdev

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** The payload for one feedback submission. Mirrors the multipart fields of the backend. */
internal class FeedbackReport(val message: String) {
    var email: String? = null
    var userId: String? = null
    var appVersion: String? = null
    var appBuild: String? = null
    var osVersion: String? = null
    var device: String? = null
    var platform: String? = null
    var environment: String? = null
    var locale: String? = null
    var sdk: String = SdkInfo.NAME
    var sdkVersion: String = SdkInfo.VERSION
    var time: String = isoNow()

    /**
     * Client-generated idempotency key, stable across retries of the same report —
     * the server dedupes on it, so the transport-error retry can't duplicate a row.
     */
    var reportId: String = UUID.randomUUID().toString()
    var metadata: Map<String, String> = emptyMap()
    var imageData: ByteArray? = null
    var imageContentType: String = "image/jpeg"

    /** JSON string for the `meta` field, or null when there is no custom metadata. */
    fun metadataJson(): String? {
        if (metadata.isEmpty()) return null
        val obj = JSONObject()
        for ((key, value) in metadata.toSortedMap()) obj.put(key, value)
        return obj.toString()
    }

    private companion object {
        fun isoNow(): String {
            val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            formatter.timeZone = TimeZone.getTimeZone("UTC")
            return formatter.format(Date())
        }
    }
}
