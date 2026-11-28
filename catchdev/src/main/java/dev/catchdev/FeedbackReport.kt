package dev.catchdev

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** The payload for one feedback submission. Mirrors the multipart fields of the backend. */
internal class FeedbackReport(message: String) {
    /**
     * Cut to [MAX_MESSAGE_LENGTH] here, where every report is built (a new one, or one read back
     * from the outbox), so no caller can send more than the backend takes.
     */
    val message: String = capMessage(message)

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

    /**
     * Serialize for the outbox's `report.json`. The `attachments` array holds the references of
     * attachments ALREADY uploaded to R2; bytes still awaiting upload live beside it as blobs
     * (see [FeedbackOutbox]). The legacy [imageData] is deliberately not persisted.
     */
    fun toJson(): JSONObject {
        val obj = JSONObject()
        obj.put("message", message)
        obj.put("type", type.wire)
        obj.put("reportId", reportId)
        obj.put("time", time)
        obj.put("sdk", sdk)
        obj.put("sdkVersion", sdkVersion)
        severity?.let { obj.put("severity", it.wire) }
        area?.let { obj.put("area", it) }
        email?.let { obj.put("email", it) }
        userId?.let { obj.put("userId", it) }
        appVersion?.let { obj.put("appVersion", it) }
        appBuild?.let { obj.put("appBuild", it) }
        osVersion?.let { obj.put("osVersion", it) }
        device?.let { obj.put("device", it) }
        platform?.let { obj.put("platform", it) }
        environment?.let { obj.put("environment", it) }
        screenName?.let { obj.put("screenName", it) }
        locale?.let { obj.put("locale", it) }
        timezone?.let { obj.put("timezone", it) }
        sessionId?.let { obj.put("sessionId", it) }
        if (metadata.isNotEmpty()) {
            val meta = JSONObject()
            for ((key, value) in metadata) meta.put(key, value)
            obj.put("metadata", meta)
        }
        if (breadcrumbs.isNotEmpty()) {
            val arr = JSONArray()
            for (crumb in breadcrumbs) arr.put(JSONObject().put("screen", crumb.screen).put("time", crumb.time))
            obj.put("breadcrumbs", arr)
        }
        if (failedRequests.isNotEmpty()) {
            val arr = JSONArray()
            for (request in failedRequests) arr.put(request.toJson())
            obj.put("failedRequests", arr)
        }
        if (attachments.isNotEmpty()) {
            val arr = JSONArray()
            for (attachment in attachments) arr.put(attachment.toJson())
            obj.put("attachments", arr)
        }
        return obj
    }

    companion object {
        /**
         * The longest `message` the backend takes. It answers a longer one with a 400, which is
         * permanent, so the report would be deleted instead of delivered.
         */
        const val MAX_MESSAGE_LENGTH = 5_000

        /**
         * [text] cut to [MAX_MESSAGE_LENGTH] UTF-16 units, which is how the backend counts, and
         * never between the two halves of a surrogate pair: half an emoji goes out as `?`.
         */
        fun capMessage(text: String): String {
            if (text.length <= MAX_MESSAGE_LENGTH) return text
            val end = if (Character.isHighSurrogate(text[MAX_MESSAGE_LENGTH - 1])) MAX_MESSAGE_LENGTH - 1 else MAX_MESSAGE_LENGTH
            return text.substring(0, end)
        }

        /** Rebuild a report persisted by [toJson]; null when the payload is unusable. */
        fun fromJson(json: JSONObject): FeedbackReport? {
            val message = json.stringOrNull("message") ?: return null
            val id = json.stringOrNull("reportId") ?: return null
            return FeedbackReport(message).apply {
                reportId = id
                json.stringOrNull("time")?.let { time = it }
                type = ReportType.values().firstOrNull { it.wire == json.stringOrNull("type") }
                    ?: ReportType.FEEDBACK
                severity = Severity.values().firstOrNull { it.wire == json.stringOrNull("severity") }
                area = json.stringOrNull("area")
                email = json.stringOrNull("email")
                userId = json.stringOrNull("userId")
                appVersion = json.stringOrNull("appVersion")
                appBuild = json.stringOrNull("appBuild")
                osVersion = json.stringOrNull("osVersion")
                device = json.stringOrNull("device")
                platform = json.stringOrNull("platform")
                environment = json.stringOrNull("environment")
                screenName = json.stringOrNull("screenName")
                locale = json.stringOrNull("locale")
                timezone = json.stringOrNull("timezone")
                sessionId = json.stringOrNull("sessionId")
                json.stringOrNull("sdk")?.let { sdk = it }
                json.stringOrNull("sdkVersion")?.let { sdkVersion = it }
                json.optJSONObject("metadata")?.let { meta ->
                    val map = mutableMapOf<String, String>()
                    for (key in meta.keys()) map[key] = meta.optString(key)
                    metadata = map
                }
                json.optJSONArray("breadcrumbs")?.let { arr ->
                    val list = mutableListOf<Breadcrumb>()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val screen = item.stringOrNull("screen") ?: continue
                        list += Breadcrumb(screen, item.optString("time"))
                    }
                    breadcrumbs = list
                }
                json.optJSONArray("failedRequests")?.let { arr ->
                    val list = mutableListOf<FailedRequest>()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        FailedRequest.fromJson(item)?.let { list += it }
                    }
                    failedRequests = list
                }
                json.optJSONArray("attachments")?.let { arr ->
                    val list = mutableListOf<Attachment>()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        Attachment.fromJson(item)?.let { list += it }
                    }
                    attachments = list
                }
            }
        }

        private fun isoNow(): String {
            val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            formatter.timeZone = TimeZone.getTimeZone("UTC")
            return formatter.format(Date())
        }
    }
}

/** `null` (not `""`) for a missing/blank key — `optString` alone can't tell them apart. */
internal fun JSONObject.stringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).ifEmpty { null }
