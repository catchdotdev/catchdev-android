package dev.catchdev

import android.graphics.Bitmap
import java.io.File
import java.util.UUID

/**
 * An attachment held locally in the reporter until send time, when its bytes are uploaded
 * to R2 via a presigned URL and turned into an [Attachment] reference. Kept local (not
 * uploaded on add) so the design's "Uploading…" send step is honest and nothing is
 * uploaded for an abandoned report.
 *
 * A screenshot's JPEG is in [data]. A file the user attached is in [file] instead, staged on
 * disk ([AttachmentStaging]), and its [data] is empty: it can be 25 MB.
 */
internal class PendingAttachment(
    val kind: AttachmentKind,
    var data: ByteArray,
    var contentType: String,
    val filename: String? = null,
    var annotated: Boolean = false,
    var thumbnail: Bitmap? = null,
    val id: String = UUID.randomUUID().toString(),
    val file: File? = null,
) {
    /** What [CatchDev.submit] persists: the bytes, or the file to copy them from. */
    fun toBlob(): PendingBlob =
        if (file != null) {
            PendingBlob(kind, contentType, filename, annotated, file)
        } else {
            PendingBlob(kind, contentType, filename, annotated, data)
        }
}

/**
 * At most [MAX] attachment references per report: the backend keeps only the first 10 it is
 * sent (`MAX_ATTACHMENTS` in backend/src/modules/feedback/index.ts), and the auto screenshot
 * is one of them. Same rule as the Apple SDK.
 */
internal object AttachmentCap {
    const val MAX = 10

    /** Shown under the reporter's tools once the limit is reached (same copy as iOS). */
    const val LIMIT_HINT = "Up to $MAX attachments"

    /**
     * Split [items] into the first [limit] to keep — screenshots first, otherwise in order — and
     * the rest, which never ships.
     */
    fun <T> split(items: List<T>, limit: Int = MAX, isScreenshot: (T) -> Boolean): Pair<List<T>, List<T>> {
        val ordered = items.filter(isScreenshot) + items.filterNot(isScreenshot)
        val keep = limit.coerceAtLeast(0)
        return ordered.take(keep) to ordered.drop(keep)
    }

    /** Which of the reporter's "Add more" tools work, given [count] attachments (in-flight reads included). */
    data class Tools(val attach: Boolean, val record: Boolean, val screenshot: Boolean, val limitReached: Boolean)

    fun tools(count: Int, hasScreenshot: Boolean): Tools {
        val full = count >= MAX
        // The Screenshot tool marks up the attached screenshot, which stays possible at the
        // limit; it only ADDS one when the user removed it.
        return Tools(attach = !full, record = !full, screenshot = !full || hasScreenshot, limitReached = full)
    }
}

/** One row in the reporter's "Included automatically" disclosure. */
internal data class DiagnosticItem(
    val id: DiagnosticId,
    val title: String,
    val value: String,
    val locked: Boolean,
)
