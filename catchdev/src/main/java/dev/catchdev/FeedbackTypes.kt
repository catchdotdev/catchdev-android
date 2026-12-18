package dev.catchdev

import org.json.JSONObject

/** Which kind of report the user is filing (reporter's segmented tabs). Sent as `type`. */
enum class ReportType(val wire: String) {
    FEEDBACK("feedback"),
    BUG("bug"),
}

/** How badly a bug affects the user (bug reports only, optional). Sent as `severity`. */
enum class Severity(val wire: String) {
    BLOCKS("blocks"),
    ANNOYING("annoying"),
    MINOR("minor"),
}

/** The kind of an uploaded attachment. */
enum class AttachmentKind(val wire: String) {
    SCREENSHOT("screenshot"),
    RECORDING("recording"),
    FILE("file"),
}

/**
 * One row in the reporter's "Included automatically" disclosure, so a user can exclude
 * individual items before sending. `SESSION` is always included (locked in the UI).
 */
enum class DiagnosticId(val wire: String) {
    SCREEN("screen"),
    VERSION("version"),
    DEVICE("device"),
    USER("user"),
    BREADCRUMBS("breadcrumbs"),
    NETWORK("network"),
    SESSION("session"),
}

/**
 * A reference to an attachment already uploaded to R2 via a backend-minted presigned PUT
 * URL. Only the lightweight reference travels in the report's `attachments` field; the
 * bytes never pass through the catch.dev API.
 */
internal data class Attachment(
    val key: String,
    val kind: AttachmentKind,
    val contentType: String,
    val size: Int,
    val filename: String? = null,
    val annotated: Boolean = false,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("key", key)
            put("kind", kind.wire)
            put("contentType", contentType)
            put("size", size)
            filename?.let { put("filename", it) }
            if (annotated) put("annotated", true)
        }

    companion object {
        /** Rebuild a reference persisted in the outbox's `report.json`. */
        fun fromJson(json: JSONObject): Attachment? {
            val key = json.stringOrNull("key") ?: return null
            return Attachment(
                key = key,
                kind = AttachmentKind.values().firstOrNull { it.wire == json.stringOrNull("kind") }
                    ?: AttachmentKind.FILE,
                contentType = json.stringOrNull("contentType") ?: "application/octet-stream",
                size = json.optInt("size", 0),
                filename = json.stringOrNull("filename"),
                annotated = json.optBoolean("annotated", false),
            )
        }
    }
}

/**
 * One failed network call captured for the "Failed network calls" diagnostic. Redacted to
 * method + scheme://host/path + status.
 */
internal data class FailedRequest(val method: String, val url: String, val status: Int) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("method", method)
            put("url", url)
            put("status", status)
        }

    companion object {
        fun fromJson(json: JSONObject): FailedRequest? {
            val method = json.stringOrNull("method") ?: return null
            val url = json.stringOrNull("url") ?: return null
            return FailedRequest(method, url, json.optInt("status", 0))
        }
    }
}

/**
 * One visited screen in the breadcrumb trail, and the trace that visit started ([Screens.traceId]).
 * A breadcrumb queued by an SDK before 0.2.8 has no trace.
 */
internal data class Breadcrumb(val screen: String, val time: String, val traceId: String? = null) {
    /** As it is sent in `meta`, and kept in the outbox's `report.json`. */
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("screen", screen)
            put("time", time)
            traceId?.let { put("traceId", it) }
        }

    companion object {
        fun fromJson(json: JSONObject): Breadcrumb? {
            val screen = json.stringOrNull("screen") ?: return null
            return Breadcrumb(screen, json.optString("time"), json.stringOrNull("traceId"))
        }
    }
}

/**
 * Whether the reporter is light or dark. Set it with [CatchDev.reporterAppearance].
 *
 * - [AUTOMATIC] (the default): as the screen it opens over. That is the phone's setting, or the
 *   app's own when the app sets one with `AppCompatDelegate.setDefaultNightMode`.
 * - [LIGHT], [DARK]: always that one. For an app that draws its own dark theme without telling
 *   Android, as a Compose theme with its own switch does.
 */
enum class ReporterAppearance { AUTOMATIC, LIGHT, DARK }
