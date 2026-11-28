package dev.catchdev

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * Uploads an attachment's bytes DIRECTLY to Cloudflare R2 via a backend-minted presigned
 * PUT URL, so large files never pass through the catch.dev API and the SDK stays
 * dependency-free (`HttpURLConnection`, mirrors the iOS URLSession uploader). Two hops:
 *   1. `POST <endpoint>/api/v1/feedback/upload-url` → `{ uploadUrl, key }`
 *   2. `PUT` the bytes to `uploadUrl`
 *
 * The bytes are streamed to the connection, so a 25 MB attachment kept on disk is never read
 * into memory whole. Both hops obey the rules in [Http]: the upload URL must be https too.
 *
 * Blocking — call from a background thread. Throws [CatchDevError] on failure.
 */
internal class AttachmentUploader(private val http: Http = Http()) {
    data class Minted(val uploadUrl: String, val key: String)

    /** Upload bytes that are already in memory (a screenshot). */
    fun upload(
        data: ByteArray,
        kind: AttachmentKind,
        contentType: String,
        filename: String?,
        annotated: Boolean,
        configuration: Configuration,
    ): Attachment =
        upload(data.size.toLong(), { ByteArrayInputStream(data) }, kind, contentType, filename, annotated, configuration)

    /** Upload a file from disk without loading it. */
    fun upload(
        file: File,
        kind: AttachmentKind,
        contentType: String,
        filename: String?,
        annotated: Boolean,
        configuration: Configuration,
    ): Attachment =
        upload(file.length(), { FileInputStream(file) }, kind, contentType, filename, annotated, configuration)

    private fun upload(
        length: Long,
        open: () -> InputStream,
        kind: AttachmentKind,
        contentType: String,
        filename: String?,
        annotated: Boolean,
        configuration: Configuration,
    ): Attachment {
        // Opened before the mint, so a file that is gone fails here without asking for an upload
        // URL it could never fill.
        return open().use { input ->
            val minted = requestUploadUrl(kind, contentType, length, filename, configuration)
            http.put(minted.uploadUrl, contentType, length, input)
            Attachment(minted.key, kind, contentType, length.toInt(), filename, annotated)
        }
    }

    fun requestUploadUrl(
        kind: AttachmentKind,
        contentType: String,
        size: Long,
        filename: String?,
        configuration: Configuration,
    ): Minted {
        val body =
            JSONObject().apply {
                put("kind", kind.wire)
                put("contentType", contentType)
                put("size", size)
                filename?.let { put("filename", it) }
            }.toString()
        val headers = mapOf("x-access-token" to configuration.apiKey, "Content-Type" to "application/json")
        val response =
            http.post(configuration.endpoint.trimEnd('/') + "/api/v1/feedback/upload-url", headers, body.toByteArray(Charsets.UTF_8))
        val json =
            try {
                JSONObject(response.body)
            } catch (e: Exception) {
                // Not Transport(e): a JSON error's message quotes the text it choked on, and that
                // text holds the upload URL.
                throw CatchDevError.Transport(Refusal("the upload-url answer was not JSON"))
            }
        val uploadUrl = json.optString("uploadUrl", "")
        val key = json.optString("key", "")
        if (uploadUrl.isEmpty() || key.isEmpty()) throw CatchDevError.Server(response.status)
        return Minted(uploadUrl, key)
    }
}
