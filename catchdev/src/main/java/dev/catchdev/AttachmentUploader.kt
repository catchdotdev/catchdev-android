package dev.catchdev

import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Uploads an attachment's bytes DIRECTLY to Cloudflare R2 via a backend-minted presigned
 * PUT URL, so large files never pass through the catch.dev API and the SDK stays
 * dependency-free (`HttpURLConnection`, mirrors the iOS URLSession uploader). Two hops:
 *   1. `POST <endpoint>/api/v1/feedback/upload-url` → `{ uploadUrl, key }`
 *   2. `PUT` the bytes to `uploadUrl`
 * Blocking — call from a background thread. Throws [CatchDevError] on failure.
 */
internal class AttachmentUploader {
    data class Minted(val uploadUrl: String, val key: String)

    fun upload(
        data: ByteArray,
        kind: AttachmentKind,
        contentType: String,
        filename: String?,
        annotated: Boolean,
        configuration: Configuration,
    ): Attachment {
        val minted = requestUploadUrl(kind, contentType, data.size, filename, configuration)
        put(data, minted.uploadUrl, contentType)
        return Attachment(minted.key, kind, contentType, data.size, filename, annotated)
    }

    fun requestUploadUrl(
        kind: AttachmentKind,
        contentType: String,
        size: Int,
        filename: String?,
        configuration: Configuration,
    ): Minted {
        val url = URL(configuration.endpoint.trimEnd('/') + "/api/v1/feedback/upload-url")
        val body =
            JSONObject().apply {
                put("kind", kind.wire)
                put("contentType", contentType)
                put("size", size)
                filename?.let { put("filename", it) }
            }.toString()
        val connection =
            (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("x-access-token", configuration.apiKey)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty(CATCHDEV_INTERNAL_HEADER, "1")
            }
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status !in 200..299) throw CatchDevError.Server(status)
            val text = connection.inputStream.bufferedReader().use(BufferedReader::readText)
            val json = JSONObject(text)
            val uploadUrl = json.optString("uploadUrl", "")
            val key = json.optString("key", "")
            if (uploadUrl.isEmpty() || key.isEmpty()) throw CatchDevError.Server(status)
            return Minted(uploadUrl, key)
        } catch (e: CatchDevError) {
            throw e
        } catch (e: Exception) {
            throw CatchDevError.Transport(e)
        } finally {
            connection.disconnect()
        }
    }

    fun put(data: ByteArray, uploadUrl: String, contentType: String) {
        val connection =
            (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = 30_000
                // Stream the known-length body instead of buffering a second in-memory copy.
                setFixedLengthStreamingMode(data.size)
                setRequestProperty("Content-Type", contentType)
                setRequestProperty(CATCHDEV_INTERNAL_HEADER, "1")
            }
        try {
            connection.outputStream.use { it.write(data) }
            val status = connection.responseCode
            if (status !in 200..299) throw CatchDevError.Server(status)
        } catch (e: CatchDevError) {
            throw e
        } catch (e: Exception) {
            throw CatchDevError.Transport(e)
        } finally {
            connection.disconnect()
        }
    }
}
