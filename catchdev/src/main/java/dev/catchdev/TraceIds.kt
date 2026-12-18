package dev.catchdev

import java.security.SecureRandom

/**
 * Ids in the format of W3C Trace Context (https://www.w3.org/TR/trace-context/), the one
 * OpenTelemetry carries a trace in from one process to the next. A trace id is 16 random bytes and
 * a span id 8, each written in lowercase hex, and neither may be all zeros. The SDK takes no
 * OpenTelemetry library: only its format and names.
 */
internal object TraceIds {
    /** Thread safe, and the system's own source: an id must not repeat on another device. */
    private val random = SecureRandom()

    private const val HEX = "0123456789abcdef"

    /** A new trace id: 32 lowercase hex characters. */
    fun traceId(): String = randomHex(16)

    /** A new span id: 16 lowercase hex characters. */
    fun spanId(): String = randomHex(8)

    /**
     * The value of a `traceparent` header for one request in [traceId]: version `00`, the trace,
     * a new span id, and the flags, `01` when [sampled] and `00` when not. 55 characters.
     */
    fun traceparent(traceId: String, sampled: Boolean): String =
        "00-$traceId-${spanId()}-${if (sampled) "01" else "00"}"

    /** [size] random bytes in hex. Bytes that are all zeros are not an id, and are drawn again. */
    internal fun randomHex(size: Int, draw: (ByteArray) -> Unit = random::nextBytes): String {
        val bytes = ByteArray(size)
        do draw(bytes) while (bytes.all { it.toInt() == 0 })
        val hex = StringBuilder(size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            hex.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return hex.toString()
    }
}
