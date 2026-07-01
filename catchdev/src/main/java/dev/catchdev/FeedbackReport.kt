package dev.catchdev

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** The payload for one feedback submission. Mirrors the multipart fields of the backend. */
internal class FeedbackReport(val message: String) {
    var type: ReportType = ReportType.FEEDBACK
    var severity: Severity? = null
    var area: String? = null

    var email: String? = null
    var userId: String? = null
    var appVersion: String? = null
    var appBuild: String? = null
    var osVersion: String? = null
    var device: String? = null
    var platform: String? = null
    var environment: String? = null
    var screenName: String? = null
    var locale: String? = null
    var timezone: String? = null
    var sdk: String = SdkInfo.NAME
    var sdkVersion: String = SdkInfo.VERSION
    var time: String = isoNow()

    /**
     * Client-generated idempotency key, stable across retries of the same report —
     * the server dedupes on it, so the transport-error retry can't duplicate a row.
     */
    var reportId: String = UUID.randomUUID().toString()
    var metadata: Map<String, String> = emptyMap()

    /** Automatically collected diagnostics, serialized into `meta` under reserved keys. */
    var breadcrumbs: List<Breadcrumb> = emptyList()
    var sessionId: String? = null
    var failedRequests: List<FailedRequest> = emptyList()

    /** References to attachments already uploaded to R2 (sent as the `attachments` field). */
    var attachments: List<Attachment> = emptyList()

    /** Legacy single screenshot (older versions); the new reporter uploads attachments. */
    var imageData: ByteArray? = null
    var imageContentType: String = "image/jpeg"

    /** JSON string for the `meta` field, or null when there is nothing to send. */
    fun metadataJson(): String? {
        // Short-circuit before touching org.json so the empty case works in plain
        // (non-Robolectric) unit tests, where org.json is stubbed.
        if (metadata.isEmpty() && breadcrumbs.isEmpty() && sessionId == null && failedRequests.isEmpty()) {
            return null
        }
        val obj = JSONObject()
        for ((key, value) in metadata.toSortedMap()) obj.put(key, value)
        if (breadcrumbs.isNotEmpty()) {
            val arr = JSONArray()
            for (crumb in breadcrumbs) {
                arr.put(JSONObject().put("screen", crumb.screen).put("time", crumb.time))
            }
            obj.put("catchdev.breadcrumbs", arr)
        }
        sessionId?.let { obj.put("catchdev.sessionId", it) }
        if (failedRequests.isNotEmpty()) {
            val arr = JSONArray()
            for (request in failedRequests) arr.put(request.toJson())
            obj.put("catchdev.failedRequests", arr)
        }
        return if (obj.length() == 0) null else obj.toString()
    }

    /** JSON string for the `attachments` field, or null when there are none. */
    fun attachmentsJson(): String? {
        if (attachments.isEmpty()) return null
        val arr = JSONArray()
        for (attachment in attachments) arr.put(attachment.toJson())
        return arr.toString()
    }

    private companion object {
        fun isoNow(): String {
            val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            formatter.timeZone = TimeZone.getTimeZone("UTC")
            return formatter.format(Date())
        }
    }
}
