package dev.catchdev

import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Builds and sends the `multipart/form-data` request for a feedback report using
 * `HttpURLConnection` — zero third-party HTTP dependency (mirrors the iOS URLSession core).
 * The connection itself, and the rules every connection obeys, are in [Http].
 */
internal class FeedbackClient(
    private val executor: Executor = Executors.newSingleThreadExecutor(),
    private val boundaryProvider: () -> String = { "catchdev-${UUID.randomUUID()}" },
    private val http: Http = Http(),
) {
    fun interface Callback {
        fun onResult(result: Result<String>)
    }

    /** What the backend acknowledged for one report POST. */
    data class SendResult(
        /** The backend's feedback id; empty when the response carried none. */
        val id: String,
        /**
         * How many of the report's listed attachment references the backend has stored, or null
         * when the response doesn't say: servers before Nov 2026 omit it, and every server
         * omits it for a report that listed none.
         */
        val attachmentsStored: Int?,
    )

    /** Construct the multipart body without sending (exposed for unit tests). */
    fun buildBody(report: FeedbackReport): MultipartFormData {
        val form = MultipartFormData(boundaryProvider())
        form.addField("message", report.message)
        form.addField("type", report.type.wire)
        report.severity?.let { form.addField("severity", it.wire) }
        report.area?.let { form.addField("area", it) }
        report.attachmentsJson()?.let { form.addField("attachments", it) }
        report.screenName?.let { form.addField("screenName", it) }
        report.traceId?.let { form.addField("traceId", it) }
        report.email?.let { form.addField("email", it) }
        report.userId?.let { form.addField("userId", it) }
        report.appVersion?.let { form.addField("appVersion", it) }
        report.appBuild?.let { form.addField("appBuild", it) }
        report.osVersion?.let { form.addField("osVersion", it) }
        report.device?.let { form.addField("device", it) }
        report.platform?.let { form.addField("platform", it) }
        report.environment?.let { form.addField("environment", it) }
        report.locale?.let { form.addField("locale", it) }
        report.timezone?.let { form.addField("timezone", it) }
        form.addField("sdk", report.sdk)
        form.addField("sdkVersion", report.sdkVersion)
        form.addField("time", report.time)
        form.addField("reportId", report.reportId)
        report.metadataJson()?.let { form.addField("meta", it) }
        report.imageData?.let {
            form.addFile("screenshot", "screenshot.jpg", report.imageContentType, it)
        }
        return form
    }

    fun send(report: FeedbackReport, configuration: Configuration, callback: Callback) {
        executor.execute {
            callback.onResult(runCatching { perform(report, configuration, retriesRemaining = 1).id })
        }
    }

    /**
     * POST the report and return what the backend acknowledged. Blocking; throws [CatchDevError]
     * ([CatchDevError.Server] for a non-2xx, [CatchDevError.Transport] otherwise). Used by the
     * outbox delivery loop, which needs the failure kind to decide "retry later" vs "give up",
     * and the stored-attachment count to tell a complete delivery from a partial one.
     */
    fun sendBlocking(report: FeedbackReport, configuration: Configuration): SendResult =
        perform(report, configuration, retriesRemaining = 1)

    private fun perform(
        report: FeedbackReport,
        configuration: Configuration,
        retriesRemaining: Int,
    ): SendResult {
        val form = buildBody(report)
        val headers = mapOf("x-access-token" to configuration.apiKey, "Content-Type" to form.contentType)
        return try {
            parse(http.post(configuration.endpoint.trimEnd('/') + "/api/v1/feedback/report", headers, form.encoded()).body)
        } catch (e: CatchDevError.Transport) {
            // A non-2xx (a redirect included) is the server's answer and is not retried here.
            if (retriesRemaining > 0) perform(report, configuration, retriesRemaining - 1) else throw e
        }
    }

    private fun parse(text: String): SendResult =
        try {
            val json = JSONObject(text)
            SendResult(json.optString("id", ""), (json.opt("attachments") as? Number)?.toInt())
        } catch (e: Exception) {
            SendResult("", null)
        }
}
