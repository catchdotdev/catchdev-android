package dev.catchdev

/** Immutable SDK configuration created by [CatchDev.start]. */
internal data class Configuration(
    val apiKey: String,
    val endpoint: String = DEFAULT_ENDPOINT,
) {
    companion object {
        /** Production catch.dev API host. */
        const val DEFAULT_ENDPOINT = "https://api.catch.dev"
    }
}

/** Optional end-user identity attached to feedback reports. */
internal data class FeedbackUser(val id: String?, val email: String?)

/** Errors surfaced by the SDK (e.g. to [CatchDev.OnFeedbackSentListener]). */
sealed class CatchDevError(message: String) : Exception(message) {
    /** `start` was not called before submitting. */
    object NotStarted : CatchDevError("CatchDev.start(context, apiKey) was not called")

    /** The server rejected the report (non-2xx). */
    class Server(val status: Int) : CatchDevError("Server returned $status")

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
 * [CatchDevOutboxFull].
 *
 * Its own type rather than a new [CatchDevError] case, so an exhaustive `when` over
 * [CatchDevError] keeps compiling. Mirrors the Apple SDK's `CatchDevAttachmentsNotDelivered`.
 */
class CatchDevAttachmentsNotDelivered(
    /** The report's client-generated id — the backend's idempotency key. */
    val reportId: String,
    /** How many of the report's attachments are not in the dashboard. */
    val missingCount: Int,
    /** The last upload error, a [CatchDevOutboxFull] on eviction, or null when the backend just didn't store a reference. */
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
