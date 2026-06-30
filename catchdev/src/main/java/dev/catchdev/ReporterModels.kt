package dev.catchdev

import android.graphics.Bitmap
import java.util.UUID

/**
 * An attachment held locally in the reporter until send time, when its bytes are uploaded
 * to R2 via a presigned URL and turned into an [Attachment] reference. Kept local (not
 * uploaded on add) so the design's "Uploading…" send step is honest and nothing is
 * uploaded for an abandoned report.
 */
internal class PendingAttachment(
    val kind: AttachmentKind,
    var data: ByteArray,
    var contentType: String,
    val filename: String? = null,
    var annotated: Boolean = false,
    var thumbnail: Bitmap? = null,
    val id: String = UUID.randomUUID().toString(),
)

/** One row in the reporter's "Included automatically" disclosure. */
internal data class DiagnosticItem(
    val id: DiagnosticId,
    val title: String,
    val value: String,
    val locked: Boolean,
)
