package dev.catchdev

import org.json.JSONObject
import java.io.File

/**
 * The raw bytes of an attachment that has NOT been uploaded yet. The reporter hands these to
 * [CatchDev.submit], which persists them before touching the network (see [FeedbackOutbox]).
 */
internal class PendingBlob(
    val kind: AttachmentKind,
    val contentType: String,
    val filename: String?,
    val annotated: Boolean,
    val data: ByteArray,
)

/**
 * A durable, on-disk queue of feedback reports awaiting delivery — what lets a submission
 * survive being offline or the app being killed. The report **and the bytes of every
 * not-yet-uploaded attachment** are written to disk BEFORE any network call, and the entry is
 * deleted only once the backend acks the report (or permanently rejects it).
 *
 * Idempotency comes from the report's stable `reportId` (the server dedupes on it), so
 * replaying a "sent but unacknowledged" report is safe. Each uploaded attachment reference is
 * folded back into `report.json` as it lands, so a replay skips uploads already done — at worst
 * a crash between the R2 PUT and the rewrite orphans one blob in R2 (no duplicate report).
 *
 * On-disk layout, one folder per entry:
 * ```
 * <filesDir>/catchdev/outbox/<reportId>/
 *   report.json          # the report; its `attachments` array holds ALREADY-UPLOADED refs
 *   blobs/<n>.bin        # pending attachment bytes, not yet uploaded
 *   blobs/<n>.json       # that blob's metadata (kind, contentType, filename, annotated)
 * ```
 *
 * Plain `java.io` + `org.json`, no dependencies. Directory-injectable for tests. All public
 * methods are synchronized — the delivery worker and a fresh submit can touch it concurrently.
 *
 * **Exactly one in-memory [Entry] per report at a time.** A worker takes ownership of an entry
 * with [hold] before delivering it; [pending] hides held entries from everyone else. Two live
 * copies of the same entry would be a correctness bug, not just wasted work: [markUploaded]
 * folds an uploaded attachment reference into *its* copy, so a second copy would POST the
 * report with an empty `attachments` list and then delete the entry that held the refs.
 */
internal class FeedbackOutbox(
    private val root: File,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxBytes: Long = MAX_BYTES,
) {
    /** One persisted attachment awaiting upload. */
    internal class PersistedBlob(
        val index: Int,
        val kind: AttachmentKind,
        val contentType: String,
        val filename: String?,
        val annotated: Boolean,
        val file: File,
    )

    /** A persisted report plus the blobs still awaiting upload, oldest-first by [FeedbackReport.time]. */
    internal class Entry(
        val reportId: String,
        val report: FeedbackReport,
        val directory: File,
        val blobs: List<PersistedBlob>,
    )

    private val lock = Any()

    /**
     * Report ids currently owned by a delivery worker. In-memory only and by design: after a
     * process death nothing is in flight, so every entry is up for grabs again on the next start.
     */
    private val held = mutableSetOf<String>()

    /**
     * Take ownership of an entry. Returns false when another worker already owns it — that
     * worker will deliver it and report the outcome, so the caller must leave it alone.
     *
     * Call this BEFORE [enqueue] for a brand-new report: the entry becomes visible to
     * [pending] the instant `report.json` lands, and a connectivity flush firing in that window
     * would otherwise load a second copy of it (see the class doc).
     */
    fun hold(reportId: String): Boolean = synchronized(lock) { held.add(reportId) }

    /** Give up ownership taken with [hold]. Always call it, even when delivery threw. */
    fun release(reportId: String) = synchronized(lock) {
        held.remove(reportId)
        Unit
    }

    /**
     * Persist a report and its pending attachment bytes. Returns false when the payload can't be
     * stored (no disk space, unwritable directory, or an entry bigger than the whole byte budget)
     * — the caller then falls back to a best-effort in-memory send.
     *
     * Deliberately returns no [Entry]: disk is the source of truth, and the delivery worker reads
     * it back itself ([entry]). Handing the caller a live [Entry] here is exactly how a stale
     * second copy used to reach the network.
     *
     * Blocking disk IO: call off the main thread.
     */
    fun enqueue(report: FeedbackReport, blobs: List<PendingBlob>): Boolean = synchronized(lock) {
        val total = blobs.sumOf { it.data.size.toLong() }
        if (total > maxBytes) return false // a single entry may never exceed the whole budget
        val directory = File(root, report.reportId)
        try {
            val blobsDir = File(directory, BLOBS)
            if (!blobsDir.mkdirs() && !blobsDir.isDirectory) return false
            blobs.forEachIndexed { index, blob ->
                File(blobsDir, "$index.bin").writeBytes(blob.data)
                File(blobsDir, "$index.json").writeText(metaJson(blob))
            }
            // report.json is written LAST: an entry only counts once it exists, so a crash
            // mid-write leaves a partial folder that load() skips (and reaps).
            writeReport(directory, report)
            enforceCapacity(keep = report.reportId)
            true
        } catch (e: Exception) {
            runCatching { directory.deleteRecursively() }
            false
        }
    }

    /**
     * Every pending entry not owned by another worker, oldest first. Corrupt/partial folders are
     * skipped and reaped.
     */
    fun pending(): List<Entry> = synchronized(lock) { loadAll().filter { it.reportId !in held } }

    /** Load one entry fresh from disk — the only way a delivery worker may obtain an [Entry]. */
    fun entry(reportId: String): Entry? = synchronized(lock) { load(File(root, reportId)) }

    /**
     * Fold a just-uploaded attachment reference into the entry's `report.json` (rewritten
     * atomically) and only then drop the blob — so a crash in between simply replays the upload
     * (or, if the rewrite landed, skips it). Never the other way around: a lost reference with a
     * deleted blob would silently ship a report with a missing attachment.
     */
    fun markUploaded(entry: Entry, blob: PersistedBlob, attachment: Attachment) = synchronized(lock) {
        entry.report.attachments = entry.report.attachments + attachment
        writeReport(entry.directory, entry.report)
        dropBlobFiles(entry, blob)
    }

    /** Forget a blob whose bytes are unreadable — the report still ships, minus that file. */
    fun dropBlob(entry: Entry, blob: PersistedBlob) = synchronized(lock) { dropBlobFiles(entry, blob) }

    /** Remove a delivered (or permanently rejected) entry. */
    fun remove(reportId: String) = synchronized(lock) {
        runCatching { File(root, reportId).deleteRecursively() }
        Unit
    }

    fun count(): Int = synchronized(lock) { loadAll().size }

    fun totalBytes(): Long = synchronized(lock) { loadAll().sumOf { bytesOf(it.directory) } }

    /** Wipe the outbox (used by [CatchDev.clearOutboxForTesting] so test launches are hermetic). */
    fun clear() = synchronized(lock) {
        runCatching { root.deleteRecursively() }
        held.clear()
    }

    // MARK: - Private

    private fun dropBlobFiles(entry: Entry, blob: PersistedBlob) {
        runCatching { blob.file.delete() }
        runCatching { File(entry.directory, "$BLOBS/${blob.index}.json").delete() }
    }

    /** Write `report.json` via a temp file + rename, so a reader never sees a half-written report. */
    private fun writeReport(directory: File, report: FeedbackReport) {
        val target = File(directory, REPORT)
        val temp = File(directory, "$REPORT.tmp")
        temp.writeText(report.toJson().toString())
        if (!temp.renameTo(target)) {
            // Rename can fail on exotic filesystems; fall back to a direct write.
            target.writeText(report.toJson().toString())
            temp.delete()
        }
    }

    private fun loadAll(): List<Entry> {
        val folders = root.listFiles() ?: return emptyList()
        val entries = mutableListOf<Entry>()
        for (folder in folders) {
            if (!folder.isDirectory) continue
            val entry = load(folder)
            if (entry == null) {
                // No (or unreadable) report.json: a crashed enqueue or a corrupt payload.
                runCatching { folder.deleteRecursively() }
                continue
            }
            entries += entry
        }
        // Ordered by the report's own ISO-8601 time (lexicographic == chronological), with the
        // id as a tie-break so eviction and flushing are deterministic.
        return entries.sortedWith(compareBy({ it.report.time }, { it.reportId }))
    }

    private fun load(folder: File): Entry? {
        val json = runCatching { JSONObject(File(folder, REPORT).readText()) }.getOrNull() ?: return null
        val report = FeedbackReport.fromJson(json) ?: return null
        val blobs = mutableListOf<PersistedBlob>()
        val blobFiles = File(folder, BLOBS).listFiles() ?: emptyArray()
        for (bin in blobFiles) {
            if (!bin.name.endsWith(".bin")) continue
            val index = bin.name.removeSuffix(".bin").toIntOrNull() ?: continue
            val meta = runCatching { JSONObject(File(folder, "$BLOBS/$index.json").readText()) }.getOrNull()
                ?: continue
            blobs += PersistedBlob(
                index = index,
                kind = AttachmentKind.values().firstOrNull { it.wire == meta.optString("kind") } ?: AttachmentKind.FILE,
                contentType = meta.optString("contentType").ifEmpty { "application/octet-stream" },
                filename = meta.optString("filename").ifEmpty { null },
                annotated = meta.optBoolean("annotated", false),
                file = bin,
            )
        }
        return Entry(report.reportId, report, folder, blobs.sortedBy { it.index })
    }

    private fun metaJson(blob: PendingBlob): String =
        JSONObject().apply {
            put("kind", blob.kind.wire)
            put("contentType", blob.contentType)
            blob.filename?.let { put("filename", it) }
            if (blob.annotated) put("annotated", true)
        }.toString()

    /**
     * Bound the outbox by BOTH a max entry count and a total byte budget, evicting oldest-first
     * — a device that stays offline (or a few ~25 MB recordings) must not fill the user's disk.
     * The entry being enqueued is never evicted, and neither is one a worker is mid-delivery on
     * (deleting its folder underneath it would strand the blobs it is uploading).
     */
    private fun enforceCapacity(keep: String) {
        val all = loadAll().toMutableList()
        var bytes = all.sumOf { bytesOf(it.directory) }
        for (entry in all.toList()) {
            if (all.size <= maxEntries && bytes <= maxBytes) break
            if (entry.reportId == keep || entry.reportId in held) continue
            bytes -= bytesOf(entry.directory)
            runCatching { entry.directory.deleteRecursively() }
            all.remove(entry)
        }
    }

    private fun bytesOf(directory: File): Long =
        directory.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    internal companion object {
        const val REPORT = "report.json"
        const val BLOBS = "blobs"

        /** Caps: 50 entries AND 50 MB — screen recordings can be ~25 MB each. */
        const val MAX_ENTRIES = 50
        const val MAX_BYTES = 50L * 1024 * 1024

        /** Default root: `<filesDir>/catchdev/outbox` — internal storage, never the cache dir. */
        fun defaultDirectory(filesDir: File): File = File(filesDir, "catchdev/outbox")
    }
}

/**
 * Drains the [FeedbackOutbox]: for each entry, upload the pending attachment blobs (folding
 * each reference back into `report.json` as it lands), POST the report, and delete the entry
 * only once the backend acks it.
 *
 * Blocking — always run on a background executor.
 */
internal class OutboxDelivery(
    private val outbox: FeedbackOutbox,
    private val client: FeedbackClient,
    private val uploader: AttachmentUploader,
) {
    /** The three terminal states of a submission. `Queued` is a success, not an error. */
    internal sealed class Outcome {
        /** The backend acked the report; [feedbackId] is the server's id. */
        data class Delivered(val feedbackId: String) : Outcome()

        /** Durably on disk, not yet delivered (offline / server unavailable). Retried later. */
        object Queued : Outcome()

        /** Permanently rejected (4xx) or unsendable — the entry is gone; surface an error. */
        data class Rejected(val error: Throwable) : Outcome()
    }

    /**
     * Deliver the entry with this id, **(re)loading it from disk**. The caller must already own
     * it ([FeedbackOutbox.hold]) and must [FeedbackOutbox.release] it afterwards.
     *
     * Loading here rather than accepting a caller-held [FeedbackOutbox.Entry] is what makes
     * "one live copy per report" enforceable: an [FeedbackOutbox.Entry] handed in from elsewhere
     * could be a stale snapshot whose `report.attachments` is missing refs another worker already
     * uploaded and folded into `report.json`.
     *
     * Returns [Outcome.Queued] when the entry is no longer on disk (evicted by the caps while the
     * delivery was pending) — there is nothing to send and nothing to report as delivered.
     */
    fun deliverHeld(reportId: String, configuration: Configuration): Outcome {
        val entry = outbox.entry(reportId) ?: return Outcome.Queued
        return deliver(entry, configuration)
    }

    /**
     * Deliver every pending entry, oldest first. Stops at the first entry that stays queued.
     * Each entry is owned for the duration of its delivery, so an entry a submit is already
     * delivering is skipped rather than sent a second time.
     */
    fun flush(configuration: Configuration, onOutcome: (Outcome) -> Unit) {
        for (entry in outbox.pending()) {
            if (!outbox.hold(entry.reportId)) continue // another worker owns it
            val outcome =
                try {
                    deliver(entry, configuration)
                } finally {
                    outbox.release(entry.reportId)
                }
            onOutcome(outcome)
            if (outcome is Outcome.Queued) return // still unreachable — don't hammer the network
        }
    }

    private fun deliver(entry: FeedbackOutbox.Entry, configuration: Configuration): Outcome {
        try {
            for (blob in entry.blobs) {
                val data = runCatching { blob.file.readBytes() }.getOrNull()
                if (data == null) {
                    outbox.dropBlob(entry, blob) // unreadable bytes: ship the report without it
                    continue
                }
                val attachment =
                    uploader.upload(data, blob.kind, blob.contentType, blob.filename, blob.annotated, configuration)
                outbox.markUploaded(entry, blob, attachment)
            }
            val id = client.sendBlocking(entry.report, configuration)
            outbox.remove(entry.reportId) // ACK-THEN-DELETE
            return Outcome.Delivered(id)
        } catch (error: Throwable) {
            if (isPermanent(error)) {
                // The server's permanent "no" (bad key, payload too large, malformed) — retrying
                // forever is pointless, so the entry goes.
                outbox.remove(entry.reportId)
                return Outcome.Rejected(error)
            }
            // Offline / 5xx / rate-limited: keep the entry and retry on reconnect or next start().
            return Outcome.Queued
        }
    }

    internal companion object {
        /**
         * The 4xx codes that mean "not now", not "no": a rate limit (429 — which our own
         * back-to-back reconnect flush can provoke), a request timeout (408), 425 Too Early, and
         * 407 Proxy Authentication Required (an intercepting proxy's verdict, never our
         * backend's). Deleting a durable entry on one of these would destroy a report — and the
         * user's attachment bytes with it — that the backend never even saw.
         */
        private val RETRYABLE_STATUSES = setOf(407, 408, 425, 429)

        /**
         * A 4xx is the server's permanent "no" — except [RETRYABLE_STATUSES]. 5xx and transport
         * errors are always retryable.
         */
        fun isPermanent(error: Throwable): Boolean =
            error is CatchDevError.Server &&
                error.status in 400..499 &&
                error.status !in RETRYABLE_STATUSES
    }
}
