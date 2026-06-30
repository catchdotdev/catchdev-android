package dev.catchdev

import java.net.URI

/**
 * Bounded store of FAILED host network calls for the reporter's "Failed network calls"
 * diagnostic. Unlike iOS (which can swizzle `URLSessionConfiguration` globally), Android
 * has no process-wide HTTP hook, so capture is **opt-in and host-fed**: the host enables it
 * (`CatchDev.isNetworkCaptureEnabled = true`) and reports failures via
 * `CatchDev.recordFailedRequest(...)` — typically from a one-line OkHttp `Interceptor` or an
 * `HttpURLConnection` wrapper (see the README). Records are REDACTED to
 * method + scheme://host/path + status.
 */
internal object CatchDevNetworkCapture {
    private const val CAPACITY = 20
    private val lock = Any()
    private val records = ArrayDeque<FailedRequest>()

    fun record(method: String, url: String, status: Int) {
        synchronized(lock) {
            records.addLast(FailedRequest(method.uppercase(), redact(url), status))
            while (records.size > CAPACITY) records.removeFirst()
        }
    }

    fun snapshot(): List<FailedRequest> = synchronized(lock) { records.toList() }

    fun clear() = synchronized(lock) { records.clear() }

    /** Keep scheme://host/path only — never the query string, headers or body. */
    private fun redact(url: String): String =
        try {
            val uri = URI(url)
            buildString {
                uri.scheme?.let { append(it).append("://") }
                uri.host?.let { append(it) }
                uri.path?.let { append(it) }
            }
        } catch (_: Exception) {
            url.substringBefore('?')
        }
}
