package dev.catchdev

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/** Immutable SDK configuration created by [CatchDev.start]. */
internal data class Configuration(
    val apiKey: String,
    val endpoint: String = DEFAULT_ENDPOINT,
) {
    /** Where a report queued under this configuration belongs. */
    val destination: Destination
        get() = Destination(Destination.canonical(endpoint), Destination.hash(apiKey))

    companion object {
        /** Production catch.dev API host. */
        const val DEFAULT_ENDPOINT = "https://api.catch.dev"
    }
}

/**
 * Which backend, and which app on it, a queued report was written for: the endpoint, and a
 * SHA-256 of the access key. Kept beside each outbox entry, so a report queued under one key is
 * never delivered with another — an app that switches account or environment, or a shared device
 * after sign-out. The key itself is never written to the device.
 */
internal data class Destination(val endpoint: String, val keyHash: String) {
    fun toJson(): String = JSONObject().put("endpoint", endpoint).put("keyHash", keyHash).toString()

    companion object {
        fun fromJson(json: JSONObject): Destination? {
            val endpoint = json.stringOrNull("endpoint") ?: return null
            val keyHash = json.stringOrNull("keyHash") ?: return null
            // Canonical on this side too, so an entry written before the rule still matches.
            return Destination(canonical(endpoint), keyHash)
        }

        /**
         * The endpoint without what doesn't change where a request goes: the letter case of the
         * scheme and host, and trailing slashes. The Apple SDK's rule, so `HTTPS://API.catch.dev/`
         * and `https://api.catch.dev` are one destination, and an app that tidies its endpoint
         * between two releases doesn't strand the reports queued under the old spelling. The path
         * keeps its case: a server may tell `/Feedback` from `/feedback`.
         *
         * Split by hand, like every other URL in the SDK, so no parser can refuse an endpoint
         * that [Http.isAllowed] took.
         */
        fun canonical(endpoint: String): String {
            val url = endpoint.trimEnd('/')
            val schemeEnd = url.indexOf("://")
            if (schemeEnd < 0) return url
            val authorityStart = schemeEnd + 3
            val authorityEnd = url.indexOfAny(charArrayOf('/', '?', '#'), authorityStart).takeIf { it >= 0 } ?: url.length
            // Credentials in front of the host, if any, keep their case.
            val hostStart = url.lastIndexOf('@', authorityEnd - 1).takeIf { it >= authorityStart }?.plus(1) ?: authorityStart
            return url.substring(0, authorityStart).lowercase(Locale.ROOT) +
                url.substring(authorityStart, hostStart) +
                url.substring(hostStart, authorityEnd).lowercase(Locale.ROOT) +
                url.substring(authorityEnd)
        }

        fun hash(apiKey: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(apiKey.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

/** Optional end-user identity attached to feedback reports. */
internal data class FeedbackUser(val id: String?, val email: String?)

/** Errors surfaced by the SDK (e.g. to [CatchDev.OnFeedbackSentListener]). */
sealed class CatchDevError(message: String) : Exception(message) {
    /** `start` was not called before submitting. */
    object NotStarted : CatchDevError("CatchDev.start(context, apiKey) was not called")

    /** The server rejected the report (non-2xx). */
    class Server internal constructor(
        val status: Int,
        /**
         * The answer's `retry-after` header as the catch.dev API sent it, or null when it sent
         * none (an upload host's is never kept). Internal: with a 429, it tells the SDK how long
         * to leave that API alone ([OutboxDelivery.waitAskedFor]).
         */
        internal val retryAfter: String?,
    ) : CatchDevError("Server returned $status") {
        constructor(status: Int) : this(status, null)
    }

    /** The network request failed. */
    class Transport(val error: Throwable) : CatchDevError("Network error: ${error.message}")
}

/**
 * The report reached the backend, but [missingCount] of its attachments never did and the SDK
 * has stopped trying. Handed to [CatchDev.OnFeedbackSentListener] as
 * `onResult(false, feedbackId, error)` — `feedbackId` is set, because the report itself is in
 * the dashboard.
 *
 * The SDK retries a failed attachment on every flush (start, reconnect, foreground) and gives up
 * only once it has failed on 5 attempts that reached the backend AND the report is at least
 * 7 days old. Without a durable outbox (disk unwritable) there is nothing to retry from, so the
 * first incomplete attempt is final; tapping Send again re-sends with the same report id. And if
 * the outbox evicts the report to stay under its caps first, [underlyingError] is a
 * [CatchDevOutboxFull]; if the report turns 30 days old first, a [CatchDevReportExpired].
 *
 * Its own type rather than a new [CatchDevError] case, so an exhaustive `when` over
 * [CatchDevError] keeps compiling. Mirrors the Apple SDK's `CatchDevAttachmentsNotDelivered`.
 */
class CatchDevAttachmentsNotDelivered(
    /** The report's client-generated id — the backend's idempotency key. */
    val reportId: String,
    /** How many of the report's attachments are not in the dashboard. */
    val missingCount: Int,
    /**
     * The last upload error, a [CatchDevOutboxFull] on eviction, a [CatchDevReportExpired] on
     * expiry, or null when the backend just didn't store a reference.
     */
    val underlyingError: Throwable?,
) : Exception("$missingCount attachment(s) of report $reportId could not be delivered", underlyingError)

/**
 * The outbox evicted this report to stay under its caps (50 reports / 50 MB). Handed to
 * [CatchDev.OnFeedbackSentListener] once for that report:
 *
 * - **Never delivered:** `onResult(false, null, CatchDevOutboxFull)` — the whole report, text
 *   included, is gone.
 * - **Report delivered, attachments still pending:** it arrives as the `underlyingError` of a
 *   [CatchDevAttachmentsNotDelivered], via `onResult(false, feedbackId, …)`.
 *
 * Its own type rather than a new [CatchDevError] case, so an exhaustive `when` over
 * [CatchDevError] keeps compiling. Mirrors the Apple SDK's `CatchDevOutboxFull`.
 */
class CatchDevOutboxFull(
    /** The report's client-generated id — the backend's idempotency key. */
    val reportId: String,
) : Exception("The feedback outbox was full, so report $reportId was dropped")

/**
 * The report waited in the outbox for 30 days without being delivered, so the SDK deleted it.
 * That takes a device that stayed offline, a server that kept failing, or an app that from then
 * on was started with a different key or endpoint: a queued report is only ever sent with the
 * key, and to the endpoint, it was written under. Handed to [CatchDev.OnFeedbackSentListener]
 * once for that report:
 *
 * - **Never delivered:** `onResult(false, null, CatchDevReportExpired)`.
 * - **Report delivered, attachments still pending:** it arrives as the `underlyingError` of a
 *   [CatchDevAttachmentsNotDelivered], via `onResult(false, feedbackId, …)`.
 *
 * Its own type rather than a new [CatchDevError] case, so an exhaustive `when` over
 * [CatchDevError] keeps compiling.
 */
class CatchDevReportExpired(
    /** The report's client-generated id — the backend's idempotency key. */
    val reportId: String,
) : Exception("Report $reportId was not delivered within 30 days, so it was dropped")
