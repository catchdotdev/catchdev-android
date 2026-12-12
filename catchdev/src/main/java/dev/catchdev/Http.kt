package dev.catchdev

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Timer
import java.util.TimerTask

/** Header marking SDK-internal traffic so network capture never records the SDK's own calls. */
internal const val CATCHDEV_INTERNAL_HEADER = "X-CatchDev-Internal"

/**
 * Every request the SDK makes goes through here, so these rules hold for all of them:
 *
 * - **https only**, except plain http to the developer's own machine. See [isAllowed].
 * - **Redirects are never followed.** The access key travels in a header and a `Location` can
 *   name any host, so a 3xx is a failed request like any other non-2xx.
 * - **Nothing waits forever.** `HttpURLConnection` bounds the connect and each read but has no
 *   write timeout: an upload to a peer that stops reading blocks for as long as the peer keeps
 *   the connection open. Until the answer starts, a watchdog closes a connection that makes no
 *   progress for [stallTimeoutMs]; the answer then has that long to finish.
 * - **A bounded answer.** At most [MAX_RESPONSE_BYTES] of a response are read.
 *
 * Plain `HttpURLConnection`, no dependency. Blocking: call from a background thread. Throws
 * [CatchDevError.Server] for a non-2xx answer (with the API's `retry-after`, when it sent one)
 * and [CatchDevError.Transport] for anything else.
 */
internal class Http(
    private val connectTimeoutMs: Int = 15_000,
    /** How long the API may take to answer; an upload's answer gets [uploadReadTimeoutMs]. */
    private val readTimeoutMs: Int = 20_000,
    private val uploadReadTimeoutMs: Int = 30_000,
    private val stallTimeoutMs: Long = 60_000,
) {
    class Response(val status: Int, val body: String)

    /** GET from the catch.dev API and return its 2xx answer. Nothing is sent but the headers. */
    fun get(url: String, headers: Map<String, String>): Response =
        exchange("GET", url, headers, 0, null, upload = false)

    /** POST a small body to the catch.dev API and return its 2xx answer. */
    fun post(url: String, headers: Map<String, String>, body: ByteArray): Response =
        exchange("POST", url, headers, body.size.toLong(), ByteArrayInputStream(body), upload = false)

    /**
     * PUT [length] bytes read from [body] to a presigned upload URL, streaming them: the body is
     * never held in memory whole. The caller closes [body].
     *
     * The URL is a credential, and an exception's message can quote the URL it failed on. So a
     * failure here says only what kind it was: nothing of the URL reaches a log line or the
     * host's error handler.
     */
    fun put(url: String, contentType: String, length: Long, body: InputStream) {
        try {
            exchange("PUT", url, mapOf("Content-Type" to contentType), length, body, upload = true)
        } catch (e: CatchDevError.Transport) {
            throw CatchDevError.Transport(Refusal("upload failed: ${failureKind(e)}"))
        }
    }

    private fun exchange(
        method: String,
        url: String,
        headers: Map<String, String>,
        length: Long,
        body: InputStream?,
        upload: Boolean,
    ): Response {
        if (!isAllowed(url)) throw CatchDevError.Transport(Refusal("not an https URL"))
        val connection =
            try {
                URL(url).openConnection() as HttpURLConnection // no network yet
            } catch (e: Exception) {
                throw CatchDevError.Transport(e)
            }
        val watchdog = Watchdog(connection, stallTimeoutMs)
        try {
            connection.requestMethod = method
            connection.doOutput = body != null
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = if (upload) uploadReadTimeoutMs else readTimeoutMs
            // An upload is streamed. A small request stays buffered, which lets the platform
            // resend it by itself when a pooled connection turns out to be dead.
            if (upload) connection.setFixedLengthStreamingMode(length)
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            connection.setRequestProperty(CATCHDEV_INTERNAL_HEADER, "1")
            if (body != null) {
                connection.outputStream.use { out ->
                    val buffer = ByteArray(CHUNK_BYTES)
                    while (true) {
                        val read = body.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        watchdog.progressed()
                    }
                }
            }
            watchdog.progressed()
            val status = connection.responseCode
            watchdog.stop() // the answer has started; readText keeps its own time from here
            if (status !in 200..299) {
                // The API's ask to be left alone (a 429 carries one). An upload host's is not
                // the API's to obey, and is not kept.
                throw CatchDevError.Server(status, if (upload) null else connection.getHeaderField("retry-after"))
            }
            // An upload's answer says nothing the status didn't.
            return Response(status, if (upload) "" else connection.inputStream.use(::readText))
        } catch (e: CatchDevError) {
            throw e
        } catch (e: Exception) {
            throw CatchDevError.Transport(if (watchdog.fired) Refusal("no progress for $stallTimeoutMs ms") else e)
        } finally {
            watchdog.stop()
            connection.disconnect()
        }
    }

    /**
     * At most [MAX_RESPONSE_BYTES], all of it within [stallTimeoutMs]. The read timeout bounds
     * each read, not their number: an answer that drips in a byte at a time would never end.
     */
    private fun readText(stream: InputStream): String {
        val deadline = System.nanoTime() + stallTimeoutMs * 1_000_000
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(CHUNK_BYTES)
        while (out.size() < MAX_RESPONSE_BYTES) {
            val read = stream.read(buffer, 0, minOf(buffer.size, MAX_RESPONSE_BYTES - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
            if (System.nanoTime() > deadline) throw Refusal("the answer did not finish within $stallTimeoutMs ms")
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /**
     * Closes [connection] once it has made no progress for [limitMs], which fails whatever call
     * its thread is blocked in: connecting, writing the body, or waiting for the answer to start.
     * Its own short-lived daemon thread per request: nothing is shared and nothing outlives the
     * request.
     */
    private class Watchdog(private val connection: HttpURLConnection, private val limitMs: Long) {
        @Volatile
        var fired = false
            private set

        @Volatile
        private var lastProgress = System.nanoTime()
        private val timer = Timer("catchdev-http-watchdog", true)

        init {
            val period = (limitMs / 4).coerceIn(25, 5_000)
            timer.schedule(
                object : TimerTask() {
                    override fun run() {
                        if (System.nanoTime() - lastProgress < limitMs * 1_000_000) return
                        fired = true
                        // Repeated on every tick until stopped: harmless, and it covers a first
                        // call that came before the connection had a socket to close.
                        runCatching { connection.disconnect() }
                    }
                },
                period,
                period,
            )
        }

        fun progressed() {
            lastProgress = System.nanoTime()
        }

        fun stop() = timer.cancel()
    }

    internal companion object {
        /** The API's answers are a few hundred bytes of JSON. */
        const val MAX_RESPONSE_BYTES = 64 * 1024

        /** Small enough that even a very slow link moves one within the stall limit. */
        private const val CHUNK_BYTES = 8 * 1024

        /**
         * Plain http, to exactly these hosts: this device, and `10.0.2.2`, which is how the
         * Android emulator reaches the machine it runs on.
         *
         * Matched on the text, with nothing between the host and the path but an optional port.
         * No URL parser is asked what the host is, so there is none to disagree with the one
         * that connects (as with `http://localhost@example.com`).
         */
        private val LOCAL_HTTP =
            Regex("""http://(localhost|127\.0\.0\.1|\[::1\]|10\.0\.2\.2)(:\d{1,5})?([/?#].*)?""", RegexOption.IGNORE_CASE)

        /**
         * Whether the SDK may send to [url]: https, or plain http to a local development host.
         * Applies to the configured endpoint and to every upload URL the backend hands out.
         */
        fun isAllowed(url: String): Boolean =
            url.startsWith("https://", ignoreCase = true) || LOCAL_HTTP.matches(url)
    }
}

/**
 * An I/O failure the SDK decided on itself. Its message is written in the SDK, so unlike a
 * platform exception's it can never quote a URL or a header value.
 */
internal class Refusal(message: String) : IOException(message)

/**
 * What an always-on log line may say about a failure: its kind, never its message. A platform
 * exception's message can quote the URL it failed on, and an upload URL is a credential.
 */
internal fun failureKind(error: Throwable): String =
    when (error) {
        is CatchDevError.Server -> "HTTP ${error.status}"
        is CatchDevError.Transport -> failureKind(error.error)
        is Refusal -> error.message ?: "refused"
        else -> error.javaClass.simpleName
    }
