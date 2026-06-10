package dev.catchdev

import java.io.ByteArrayOutputStream

/**
 * Minimal `multipart/form-data` encoder (RFC 7578). Pure JVM, no dependencies — kept
 * small and easy to unit test.
 */
internal class MultipartFormData(val boundary: String) {
    private val body = ByteArrayOutputStream()

    val contentType: String
        get() = "multipart/form-data; boundary=$boundary"

    fun addField(name: String, value: String) {
        append("--$boundary\r\n")
        append("Content-Disposition: form-data; name=\"${sanitize(name)}\"\r\n\r\n")
        append("$value\r\n")
    }

    fun addFile(name: String, filename: String, contentType: String, data: ByteArray) {
        append("--$boundary\r\n")
        append(
            "Content-Disposition: form-data; name=\"${sanitize(name)}\"; " +
                "filename=\"${sanitize(filename)}\"\r\n",
        )
        append("Content-Type: $contentType\r\n\r\n")
        body.write(data)
        append("\r\n")
    }

    // Names/filenames are ASCII literals here, but strip CR/LF/quote defensively so a
    // header can never be injected (RFC 7578 §5.1). Field values are safe in the UTF-8 body.
    private fun sanitize(headerValue: String): String =
        headerValue.replace("\r", "").replace("\n", "").replace("\"", "%22")

    /** The full encoded body including the closing boundary. */
    fun encoded(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(body.toByteArray())
        out.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    private fun append(s: String) {
        body.write(s.toByteArray(Charsets.UTF_8))
    }
}
