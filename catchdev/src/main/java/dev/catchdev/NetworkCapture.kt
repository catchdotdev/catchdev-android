package dev.catchdev

/**
 * Bounded store of FAILED host network calls for the reporter's "Failed network calls"
 * diagnostic. As on iOS, the SDK doesn't intercept the host's networking (that would break
 * its cookies, auth and certificate pinning), so capture is **opt-in and host-fed**: the host
 * enables it (`CatchDev.isNetworkCaptureEnabled = true`) and reports failures via
 * `CatchDev.recordFailedRequest(...)`, typically from a one-line OkHttp `Interceptor`
 * (https://catch.dev/docs/android#failed-network-calls). Records are REDACTED to
 * method + scheme://host/path + status — see [redact].
 */
internal object CatchDevNetworkCapture {
    private const val CAPACITY = 20

    /**
     * The longest method and URL kept. The host passes both in, and all twenty records travel in
     * the report's `meta` field, which the backend drops whole above 16 KB: without a bound, a few
     * long URLs would cost the report its breadcrumbs and the app's own metadata. Same as iOS.
     */
    internal const val MAX_METHOD_LENGTH = 16
    internal const val MAX_URL_LENGTH = 300

    /** `scheme://authority/path`, or `//authority/path`. A backslash ends the authority too. */
    private val HIERARCHICAL = Regex("""^(?:([A-Za-z][A-Za-z0-9+.\-]*):)?//([^/\\]*)(.*)$""", RegexOption.DOT_MATCHES_ALL)
    private val OPAQUE = Regex("""^[A-Za-z][A-Za-z0-9+.\-]*:""")

    /** Names whose values are credentials more often than not. Matching too much costs nothing. */
    private val SENSITIVE_NAME =
        Regex("token|key|secret|pass|pwd|sig|auth|session|code|credential|x-amz-", RegexOption.IGNORE_CASE)

    private val lock = Any()
    private val records = ArrayDeque<FailedRequest>()

    fun record(method: String, url: String, status: Int) {
        synchronized(lock) {
            records.addLast(FailedRequest(method.uppercase().take(MAX_METHOD_LENGTH), redact(url).take(MAX_URL_LENGTH), status))
            while (records.size > CAPACITY) records.removeFirst()
        }
    }

    fun snapshot(): List<FailedRequest> = synchronized(lock) { records.toList() }

    fun clear() = synchronized(lock) { records.clear() }

    /**
     * Keep `scheme://host/path` only. Dropped: the query string and the fragment, credentials in
     * the authority (`user:password@`), the port, and path parameters (`;jsessionid=…`). A path
     * segment written as `name=value` loses its value when the name looks like a credential.
     *
     * Split by hand rather than with `java.net.URI`, which rejects many URLs apps really send (a
     * space, a `|`, a `{`): whatever it rejected used to be kept whole up to the `?`, credentials
     * and fragment included.
     */
    internal fun redact(url: String): String {
        // Everything from the first '?' or '#' on is query or fragment.
        val base = url.trim().substringBefore('#').substringBefore('?')
        HIERARCHICAL.find(base)?.let { match ->
            val (scheme, authority, path) = match.destructured
            val hostAndPort = authority.substringAfterLast('@') // no credentials
            val host = if (hostAndPort.startsWith("[")) hostAndPort.substringBefore(']') + "]" else hostAndPort.substringBefore(':')
            return (if (scheme.isEmpty()) "//" else "$scheme://") + host + redactPath(path)
        }
        // mailto:, tel:, data: — what follows the scheme is not a path, and may be personal.
        OPAQUE.find(base)?.let { return it.value }
        return redactPath(base)
    }

    private fun redactPath(path: String): String =
        path.split('/').joinToString("/") { segment ->
            val plain = segment.substringBefore(';') // no path parameters
            val name = plain.substringBefore('=', missingDelimiterValue = "")
            if (name.isNotEmpty() && SENSITIVE_NAME.containsMatchIn(name)) "$name=REDACTED" else plain
        }
}
