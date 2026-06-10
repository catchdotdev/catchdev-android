package dev.catch.catchdev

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
