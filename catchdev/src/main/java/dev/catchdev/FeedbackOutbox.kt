package dev.catchdev

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An attachment that has NOT been uploaded yet. The reporter hands these to [CatchDev.submit],
 * which persists them before touching the network (see [FeedbackOutbox]).
 *
 * A screenshot comes as bytes. A file the user attached comes as a file: it can be 25 MB and a
 * report can carry ten, so it is copied and uploaded as a stream and never loaded into memory.
 */
internal class PendingBlob private constructor(
    val kind: AttachmentKind,
    val contentType: String,
    val filename: String?,
    val annotated: Boolean,
    private val data: ByteArray?,
    private val file: File?,
) {
    constructor(kind: AttachmentKind, contentType: String, filename: String?, annotated: Boolean, data: ByteArray) :
        this(kind, contentType, filename, annotated, data, null)

    constructor(kind: AttachmentKind, contentType: String, filename: String?, annotated: Boolean, file: File) :
        this(kind, contentType, filename, annotated, null, file)

    /**
     * Whether the bytes are still there to send. A staged file can be gone by Send: a `start()`
     * in another process of the app reaps staging folders it doesn't know are in use, once they
     * are a day old.
     */
    fun isAvailable(): Boolean = data != null || file!!.let { it.isFile && it.canRead() }

    /**
     * Put the bytes in [target]. Returns false, and writes nothing, when the source file can't be
     * opened (see [isAvailable]); throws when [target] can't be written.
     */
    fun writeTo(target: File): Boolean {
        if (data != null) {
            target.writeBytes(data)
            return true
        }
        // Opened before the target exists: a source that's gone is told apart from a full disk.
        val source = try {
            FileInputStream(file!!)
        } catch (e: Exception) {
            return false
        }
        source.use { input -> target.outputStream().use { input.copyTo(it) } }
        return true
    }

    /** Upload straight from where the bytes are — for a send that could not be persisted. */
    fun upload(uploader: AttachmentUploader, configuration: Configuration): Attachment =
        if (data != null) {
            uploader.upload(data, kind, contentType, filename, annotated, configuration)
        } else {
            uploader.upload(file!!, kind, contentType, filename, annotated, configuration)
        }

    companion object {
        /** Logged, debug logging or not, when an attachment is left out of its report. No file name: it can be personal. */
        fun unreadableWarning(reportId: String, blob: PendingBlob) =
            "report $reportId: a ${blob.kind.wire} attachment could not be read and was left out; the rest of the report is sent"
    }
}

/**
 * A durable, on-disk queue of feedback reports awaiting delivery — what lets a submission
 * survive being offline or the app being killed. The report **and the bytes of every
 * not-yet-uploaded attachment** are written to disk BEFORE any network call, and the entry is
 * deleted only once the backend has acked the report AND stored every attachment — or has
 * permanently rejected the report, or the SDK has given up on the attachments (see
 * [OutboxDelivery]).
 *
 * Idempotency comes from the report's stable `reportId` (the server dedupes on it), so
 * replaying a "sent but unacknowledged" report is safe.
 *
 * **An upload is recorded in exactly ONE place: the blob's own descriptor.** When a blob's bytes
 * reach R2, the reference they earned — the blob's *receipt* — is written into
 * `blobs/<n>.json` (a single atomic write), and only then are the bytes deleted. An entry's
 * `report.attachments` is DERIVED from the receipts when it is read back ([entry]), never stored
 * a second time. So a reference and its bytes can never disagree, and if the receipt cannot be
 * written (disk full) NOTHING is dropped — the bytes stay pending and the retry re-uploads them
 * (at worst one orphaned object in R2, never a lost attachment). The previous design recorded an
 * upload in two places — append the reference to `report.json`, then delete the bytes — where a
 * failed rewrite of `report.json` threw straight out of the delivery worker.
 *
 * On-disk layout, one folder per entry (rooted in `noBackupFilesDir` — see [defaultDirectory]):
 * ```
 * <noBackupFilesDir>/catchdev/outbox/<reportId>/
 *   report.json          # the report AS SUBMITTED; written once, never rewritten
 *   destination.json     # the endpoint and a hash of the access key the report was queued under
 *   blobs/<n>.bin        # pending attachment bytes, not yet uploaded (deleted once they land)
 *   blobs/<n>.json       # that blob's descriptor (kind, contentType, …) + its receipt, once uploaded
 *   attempts             # how many acked-but-incomplete deliveries this entry has had (absent = 0);
 *                        # its modification time is when the last one happened
 *   feedback-id          # the backend's id for the report, once a POST has been acked
 * <noBackupFilesDir>/catchdev/outbox/retry-after.json
 *                        # per destination, when its backend may next be contacted ([deferUntil])
 * ```
 *
 * **An entry is only ever delivered to its own [Destination]** — see [claim]. The host can start
 * the SDK again with another key or endpoint (a second account, another environment), and the
 * reports queued before that are not that app's to receive. An entry for another destination
 * stays queued; every entry is dropped once it is [MAX_AGE_MS] old ([expire]).
 *
 * An entry never holds more than [AttachmentCap.MAX] attachments — the backend keeps only the
 * first 10 references — so extras are dropped, screenshot first, both on [enqueue] and when a
 * restored entry is read back.
 *
 * Plain `java.io` + `org.json`, no dependencies. Directory-injectable for tests. All public
 * methods are synchronized — the delivery worker and a fresh submit can touch it concurrently —
 * and **none of them throws**: an outbox mutation escaping a background executor would kill the
 * host process and strand the reporter on its un-dismissable "Sending report…" overlay.
 *
 * **Exactly one in-memory [Entry] per report at a time.** A worker takes ownership of an entry
 * with [hold] before delivering it; [pending] hides held entries from everyone else and the caps
 * never evict one. Two live copies of the same entry would be a correctness bug, not just wasted
 * work: each would upload the same bytes and one would POST the report before the other's
 * receipts were written.
 */
internal class FeedbackOutbox(
    private val root: File,
    maxEntries: Int = MAX_ENTRIES,
    maxBytes: Long = MAX_BYTES,
    /**
     * Told about every entry the caps evict or that expires, after the outbox lock is released,
     * so the host can hear that report's final outcome. Never let it throw (it is guarded anyway).
     */
    private val onEvicted: (EvictedReport) -> Unit = {},
) {
    /** What the outbox destroyed undelivered: enough for the listener to report it truthfully. */
    internal data class EvictedReport(
        val reportId: String,
        /** The backend's id, if a POST for this report was ever acked. */
        val feedbackId: String?,
        /** Acked-but-incomplete attempts; 0 means the report never reached the backend. */
        val attempts: Int,
        /** Attachments whose bytes never uploaded. */
        val missingAttachments: Int,
        /** True when it was dropped for its age ([expire]); false when the caps evicted it. */
        val expired: Boolean = false,
    )

    private val maxEntries: Int = maxEntries.coerceAtLeast(1)
    private val maxBytes: Long = maxBytes.coerceAtLeast(1)

    /** One persisted attachment whose bytes are still awaiting upload. */
    internal class PersistedBlob(
        val index: Int,
        val kind: AttachmentKind,
        val contentType: String,
        val filename: String?,
        val annotated: Boolean,
        val file: File,
    )

    /**
     * A persisted report plus the blobs still awaiting upload. `report.attachments` already
     * carries the receipts of every blob that has landed, so a replay only uploads what is left.
     */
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
     * Persist a report and its pending attachment bytes, for delivery to [destination] and
     * nowhere else. Returns false only when the payload can't be *written* (no disk space,
     * unwritable directory) — the caller then falls back to a best-effort in-memory send. An
     * attachment whose source file can't be read is left out, with a warning, and the rest of the
     * report is persisted.
     *
     * An entry larger than the whole byte budget is still persisted: refusing it would mean an
     * offline user with one big recording loses the report outright, which is precisely what the
     * outbox exists to prevent. [enforceCapacity] keeps such an entry AND refuses to let it
     * cannibalise the others.
     *
     * Deliberately returns no [Entry]: disk is the source of truth, and the delivery worker reads
     * it back itself ([entry]). Handing the caller a live [Entry] here is exactly how a stale
     * second copy used to reach the network.
     *
     * Blocking disk IO: call off the main thread.
     */
    fun enqueue(report: FeedbackReport, blobs: List<PendingBlob>, destination: Destination): Boolean {
        val evicted = mutableListOf<EvictedReport>()
        val persisted = synchronized(lock) {
            val directory = File(root, report.reportId)
            try {
                val blobsDir = File(directory, BLOBS)
                if (!blobsDir.mkdirs() && !blobsDir.isDirectory) return false
                val kept = capped(report, blobs)
                kept.forEachIndexed { index, blob ->
                    if (!blob.writeTo(File(blobsDir, "$index.bin"))) {
                        // The source file is gone or unreadable. Failing the entry would leave the
                        // whole report to the in-memory fallback: not durable, and it asked for an
                        // upload URL for the missing file. Leave this one out; an index gap is fine.
                        CatchDev.warn(PendingBlob.unreadableWarning(report.reportId, blob))
                        return@forEachIndexed
                    }
                    writeAtomically(File(blobsDir, "$index.json"), descriptorJson(index, blob))
                }
                writeAtomically(File(directory, DESTINATION), destination.toJson())
                // report.json is written LAST: an entry only counts once it exists, so a crash
                // mid-write leaves a partial folder that headers() skips (and reaps).
                writeAtomically(File(directory, REPORT), report.toJson().toString())
                enforceCapacity(keep = report.reportId, evicted = evicted)
                true
            } catch (e: Throwable) {
                // A half-written entry has no readable report.json, so nothing can see it — and
                // the blob bytes already written would sit on disk forever, counted by no cap.
                // Take the folder with us and let the caller fall back to an in-memory send.
                runCatching { directory.deleteRecursively() }
                false
            }
        }
        // Outside the lock: the hook reaches the host's listener.
        for (victim in evicted) runCatching { onEvicted(victim) }
        return persisted
    }

    /** At most [AttachmentCap.MAX] attachments per report, screenshot first; a warning per drop. */
    private fun capped(report: FeedbackReport, blobs: List<PendingBlob>): List<PendingBlob> {
        val (kept, dropped) = AttachmentCap.split(blobs, AttachmentCap.MAX - report.attachments.size) {
            it.kind == AttachmentKind.SCREENSHOT
        }
        for (blob in dropped) {
            CatchDev.warn("report ${report.reportId} has more than ${AttachmentCap.MAX} attachments: dropped a ${blob.kind.wire} attachment")
        }
        return kept
    }

    /**
     * Every pending entry not owned by another worker, oldest first. Corrupt/partial folders are
     * skipped and reaped.
     */
    fun pending(): List<Entry> = synchronized(lock) {
        headersLocked()
            .filter { it.reportId !in held }
            .mapNotNull { loadLocked(File(root, it.reportId)) }
    }

    /** Load one entry fresh from disk — the only way a delivery worker may obtain an [Entry]. */
    fun entry(reportId: String): Entry? = synchronized(lock) { loadLocked(File(root, reportId)) }

    /**
     * Whether this entry may be delivered to [destination]: only when that is where it was queued
     * for. The rule that keeps one account's reports out of another's dashboard — every delivery
     * asks it first ([OutboxDelivery]).
     *
     * An entry with no `destination.json` was written by an SDK that kept none. It is adopted:
     * stamped with [destination], once, and delivered there. Those reports were already going to
     * whichever configuration flushed first; dropping them instead would lose every report
     * queued before an upgrade. If the stamp can't be written, the entry waits.
     */
    fun claim(reportId: String, destination: Destination): Boolean = synchronized(lock) {
        val folder = File(root, reportId)
        val file = File(folder, DESTINATION)
        if (file.exists()) {
            // Unreadable counts as somewhere else: the entry stays put until it expires.
            val queuedFor = runCatching { Destination.fromJson(JSONObject(file.readText())) }.getOrNull()
            return@synchronized queuedFor == destination
        }
        File(folder, REPORT).isFile && runCatching { writeAtomically(file, destination.toJson()) }.isSuccess
    }

    /**
     * Drop every entry at least [maxAgeMs] old, by the report's own time — whatever it was still
     * waiting for: a connection, a server that kept failing, or a key and endpoint the app no
     * longer starts with. Without this, a report queued for an account that never signs in again
     * would stay on the device for good.
     *
     * Entries a worker is delivering are left for the next pass. Never silent: each one is logged
     * and, after the lock is released, reported through `onEvicted`.
     */
    fun expire(now: Long, maxAgeMs: Long = MAX_AGE_MS) {
        val expired = mutableListOf<EvictedReport>()
        synchronized(lock) {
            for (header in headersLocked()) {
                if (header.reportId in held) continue
                // A time that doesn't parse says nothing, so go by when the entry was written.
                val queuedAt = Timestamps.parse(header.time) ?: File(File(root, header.reportId), REPORT).lastModified()
                if (now - queuedAt >= maxAgeMs) expired += dropLocked(header.reportId, expired = true)
            }
        }
        for (victim in expired) runCatching { onEvicted(victim) }
    }

    /**
     * Record that a blob's bytes reached R2: write its **receipt** (the reference they earned)
     * into the blob's descriptor with one atomic write, and only then delete the bytes. Doing
     * this per attachment is what makes a replay skip uploads that already succeeded; a crash
     * between the R2 PUT and the receipt orphans at most one object in R2 — never a duplicate
     * report, never a lost reference.
     *
     * **Never throws, and never drops anything it failed to record.** If the receipt cannot be
     * written (disk full, directory gone) the bytes stay exactly where they are and the retry
     * re-uploads them. The old implementation rewrote `report.json` here and let the resulting
     * `IOException` escape the delivery worker entirely — killing the executor thread, hanging
     * the reporter's "Sending report…" overlay, and aborting the rest of the flush.
     *
     * Idempotent per blob index: a descriptor that already carries a receipt records nothing.
     * (A `report.attachments.contains(attachment)` check could not do this job — a second upload
     * of the same bytes earns a *different* R2 key, so the two references never compare equal and
     * the same evidence would be listed twice.)
     */
    fun markUploaded(reportId: String, blobIndex: Int, attachment: Attachment) = synchronized(lock) {
        val descriptor = descriptorLocked(reportId, blobIndex) ?: return@synchronized
        if (descriptor.attachment != null) return@synchronized // already recorded
        val recorded = runCatching {
            writeAtomically(
                File(blobsDirectory(reportId), "$blobIndex.json"),
                descriptor.copy(attachment = attachment).toJson(),
            )
        }.isSuccess
        // The receipt did NOT land: do NOT touch the bytes. They are the only copy of the user's
        // evidence, and the retry re-uploads them.
        if (!recorded) return@synchronized
        runCatching { File(blobsDirectory(reportId), "$blobIndex.bin").delete() }
        Unit
    }

    /**
     * The receipt for one blob: the R2 reference it earned, or null if it never uploaded. This is
     * the *proof* a delivery needs before it may treat missing bytes as "already uploaded" and
     * ship the report without them — see [OutboxDelivery.deliver].
     */
    fun uploadedAttachment(reportId: String, blobIndex: Int): Attachment? =
        synchronized(lock) { descriptorLocked(reportId, blobIndex)?.attachment }

    /**
     * Count one more delivery attempt that reached the backend (the report POST got a 2xx) but
     * left attachments missing, and return the new total. It lives in the entry's own `attempts`
     * file — `report.json` is written once and never rewritten — so it survives process death.
     * Offline attempts never get here, so time spent offline never uses up the limit.
     *
     * Never throws. If the count can't be written, this attempt's total is still returned; the
     * next attempt re-reads the old value, which can only postpone giving up, never lose data.
     */
    fun recordIncompleteAttempt(reportId: String, feedbackId: String?, at: Long): Int = synchronized(lock) {
        val next = attemptsLocked(reportId) + 1
        runCatching {
            val file = File(File(root, reportId), ATTEMPTS)
            writeAtomically(file, next.toString())
            // The file's mtime IS the time of the last counted attempt — the backoff reads it,
            // so it survives relaunches without a timestamp format of its own.
            file.setLastModified(at)
        }
        if (feedbackId != null) {
            runCatching { writeAtomically(File(File(root, reportId), FEEDBACK_ID), feedbackId) }
        }
        next
    }

    /** The count [recordIncompleteAttempt] has reached for this entry; 0 for a fresh one. */
    fun incompleteAttempts(reportId: String): Int = synchronized(lock) { attemptsLocked(reportId) }

    /** When the last counted attempt happened (epoch millis), or null if there was none. */
    fun lastAttemptAt(reportId: String): Long? = synchronized(lock) {
        val file = File(File(root, reportId), ATTEMPTS)
        if (attemptsLocked(reportId) < 1 || !file.isFile) null else file.lastModified()
    }

    /**
     * The time (epoch millis) before which the backend at [destination] asked not to be
     * contacted, from its last 429; null when there is none on record. Kept on disk, so a
     * relaunch waits just the same, and [purge] leaves it. Whether it still holds is
     * [OutboxDelivery.holds]'s to say.
     */
    fun deferredUntil(destination: Destination): Long? = synchronized(lock) { deferralsLocked()[destination] }

    /**
     * Record that [destination] may not be contacted before [until]. A wait on record that still
     * holds at [now] and ends later stays: two requests in flight can both be refused, and
     * neither answer may be cut short. Every wait that no longer holds goes, the one recorded
     * while the device clock was far ahead included, which would otherwise outrank every wait
     * after it. Never throws: a time that can't be written is lost, and the next flush contacts
     * the backend as it would have without it.
     */
    fun deferUntil(destination: Destination, until: Long, now: Long) = synchronized(lock) {
        val waits = deferralsLocked().filterValues { OutboxDelivery.holds(it, now) }.toMutableMap()
        if ((waits[destination] ?: Long.MIN_VALUE) >= until) return@synchronized
        waits[destination] = until
        runCatching {
            root.mkdirs()
            val records = JSONArray()
            for ((where, time) in waits) {
                records.put(JSONObject().put("endpoint", where.endpoint).put("keyHash", where.keyHash).put("notBefore", time))
            }
            writeAtomically(File(root, RETRY_AFTER), records.toString())
        }
        Unit
    }

    /**
     * Leave one pending attachment out of its report for good: its bytes and its descriptor go,
     * so no delivery waits for it again. Never throws.
     */
    fun dropBlob(reportId: String, blobIndex: Int) = synchronized(lock) {
        runCatching { File(blobsDirectory(reportId), "$blobIndex.bin").delete() }
        runCatching { File(blobsDirectory(reportId), "$blobIndex.json").delete() }
        Unit
    }

    /** Remove a delivered (or permanently rejected) entry. */
    fun remove(reportId: String) = synchronized(lock) {
        runCatching { File(root, reportId).deleteRecursively() }
        Unit
    }

    /** Every entry on disk, held ones included. */
    fun count(): Int = synchronized(lock) { headersLocked().size }

    /**
     * Total *payload* bytes currently queued: the bytes still awaiting upload. Bytes that already
     * reached R2 no longer count — they are gone from disk, and their receipt is a few hundred.
     */
    fun totalBytes(): Long = synchronized(lock) { headersLocked().sumOf { it.byteCost } }

    /** Wipe the outbox (used by [CatchDev.clearOutboxForTesting] so test launches are hermetic). */
    fun clear() = synchronized(lock) {
        runCatching { root.deleteRecursively() }
        held.clear()
    }

    // MARK: - Private

    /** One blob's on-disk descriptor: what it is, plus its receipt once its bytes have landed. */
    private data class Descriptor(
        val index: Int,
        val kind: AttachmentKind,
        val contentType: String,
        val filename: String?,
        val annotated: Boolean,
        /** The R2 reference the bytes earned. Null while they are still pending. */
        val attachment: Attachment?,
    ) {
        fun toJson(): String =
            JSONObject().apply {
                put("kind", kind.wire)
                put("contentType", contentType)
                filename?.let { put("filename", it) }
                if (annotated) put("annotated", true)
                attachment?.let { put("attachment", it.toJson()) }
            }.toString()

        companion object {
            fun fromJson(index: Int, json: JSONObject) =
                Descriptor(
                    index = index,
                    kind = AttachmentKind.values().firstOrNull { it.wire == json.stringOrNull("kind") }
                        ?: AttachmentKind.FILE,
                    contentType = json.stringOrNull("contentType") ?: "application/octet-stream",
                    filename = json.stringOrNull("filename"),
                    annotated = json.optBoolean("annotated", false),
                    attachment = json.optJSONObject("attachment")?.let { Attachment.fromJson(it) },
                )
        }
    }

    /** Just enough of an entry to ORDER and BOUND it — no attachment bytes are read. */
    private class Header(val reportId: String, val time: String, val byteCost: Long)

    private fun blobsDirectory(reportId: String) = File(File(root, reportId), BLOBS)

    private fun attemptsLocked(reportId: String): Int =
        runCatching { File(File(root, reportId), ATTEMPTS).readText().trim().toInt() }.getOrDefault(0)

    private fun feedbackIdLocked(reportId: String): String? =
        runCatching { File(File(root, reportId), FEEDBACK_ID).readText().trim() }.getOrNull()?.ifEmpty { null }

    /** Every wait on record ([deferUntil]), by destination. A file that won't read holds none. */
    private fun deferralsLocked(): Map<Destination, Long> {
        val records = runCatching { JSONArray(File(root, RETRY_AFTER).readText()) }.getOrNull() ?: return emptyMap()
        val waits = mutableMapOf<Destination, Long>()
        for (i in 0 until records.length()) {
            val record = records.optJSONObject(i) ?: continue
            val destination = Destination.fromJson(record) ?: continue
            val until = record.optLong("notBefore", 0L)
            if (until > (waits[destination] ?: 0L)) waits[destination] = until
        }
        return waits
    }

    private fun descriptorJson(index: Int, blob: PendingBlob): String =
        Descriptor(index, blob.kind, blob.contentType, blob.filename, blob.annotated, attachment = null).toJson()

    /** Write via a temp file + rename, so a reader never sees a half-written file. */
    private fun writeAtomically(target: File, contents: String) {
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(contents)
        if (!temp.renameTo(target)) {
            // Rename can fail on exotic filesystems; fall back to a direct write.
            target.writeText(contents)
            temp.delete()
        }
    }

    private fun readReport(folder: File): FeedbackReport? {
        val json = runCatching { JSONObject(File(folder, REPORT).readText()) }.getOrNull() ?: return null
        return FeedbackReport.fromJson(json)
    }

    /** Every blob descriptor of one entry (pending AND uploaded), ordered by index. */
    private fun descriptorsLocked(folder: File): List<Descriptor> {
        val files = File(folder, BLOBS).listFiles() ?: return emptyList()
        val descriptors = mutableListOf<Descriptor>()
        for (file in files) {
            if (!file.name.endsWith(".json")) continue
            val index = file.name.removeSuffix(".json").toIntOrNull() ?: continue
            val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: continue
            descriptors += Descriptor.fromJson(index, json)
        }
        return descriptors.sortedBy { it.index }
    }

    private fun descriptorLocked(reportId: String, index: Int): Descriptor? {
        val file = File(blobsDirectory(reportId), "$index.json")
        val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return null
        return Descriptor.fromJson(index, json)
    }

    /**
     * Load one entry. `report.attachments` is the report AS SUBMITTED plus the receipts of every
     * blob that has already landed — the receipts are the single authority on what reached R2 —
     * and `blobs` lists only the ones whose bytes are still there to upload.
     */
    private fun loadLocked(folder: File): Entry? {
        val report = readReport(folder) ?: return null
        report.attachments = report.attachments.take(AttachmentCap.MAX)
        // An entry written before the cap (or by any other path) can hold more than the backend
        // keeps. Drop the extras for good, screenshot first, so nothing waits on them.
        val (descriptors, dropped) = AttachmentCap.split(descriptorsLocked(folder), AttachmentCap.MAX - report.attachments.size) {
            it.kind == AttachmentKind.SCREENSHOT
        }
        for (extra in dropped) {
            runCatching { File(File(folder, BLOBS), "${extra.index}.bin").delete() }
            runCatching { File(File(folder, BLOBS), "${extra.index}.json").delete() }
            CatchDev.warn("report ${report.reportId} has more than ${AttachmentCap.MAX} attachments: dropped a ${extra.kind.wire} attachment")
        }
        report.attachments = report.attachments + descriptors.mapNotNull { it.attachment }
        val pending = descriptors.mapNotNull { descriptor ->
            if (descriptor.attachment != null) return@mapNotNull null
            val bytes = File(File(folder, BLOBS), "${descriptor.index}.bin")
            // A descriptor with neither a receipt nor its bytes is not deliverable — treat it as
            // gone rather than shipping a reference to nothing.
            if (!bytes.isFile) return@mapNotNull null
            PersistedBlob(
                index = descriptor.index,
                kind = descriptor.kind,
                contentType = descriptor.contentType,
                filename = descriptor.filename,
                annotated = descriptor.annotated,
                file = bytes,
            )
        }
        return Entry(report.reportId, report, folder, pending)
    }

    /**
     * Every entry's header, oldest first — by the report's own ISO-8601 time (lexicographic ==
     * chronological), with the id as a tie-break so eviction and flushing are deterministic.
     * Corrupt/half-written folders are reaped on the way past, as are bytes whose receipt is
     * already on disk (the residue of a crash between the two).
     */
    private fun headersLocked(): List<Header> {
        val folders = root.listFiles() ?: return emptyList()
        val headers = mutableListOf<Header>()
        for (folder in folders) {
            if (!folder.isDirectory) continue
            val report = readReport(folder)
            if (report == null) {
                // No (or unreadable) report.json: a crashed enqueue or a corrupt payload. Nothing
                // can see it and no cap accounts for its bytes — reap it.
                runCatching { folder.deleteRecursively() }
                continue
            }
            var pendingBytes = 0L
            for (descriptor in descriptorsLocked(folder)) {
                val bytes = File(File(folder, BLOBS), "${descriptor.index}.bin")
                if (!bytes.isFile) continue
                if (descriptor.attachment != null) {
                    // The receipt IS the reference; these bytes are no longer deliverable.
                    runCatching { bytes.delete() }
                    continue
                }
                pendingBytes += bytes.length()
            }
            headers += Header(report.reportId, report.time, pendingBytes)
        }
        return headers.sortedWith(compareBy({ it.time }, { it.reportId }))
    }

    /**
     * Delete an entry the outbox is giving up on — the caps evicted it, or it [expired] — and
     * return what was lost. Never silent. An entry with recorded attempts has already had its
     * report acked, so only its unsent attachments are lost; any other loses the whole report.
     */
    private fun dropLocked(reportId: String, expired: Boolean): EvictedReport {
        val attempts = attemptsLocked(reportId)
        val folder = File(root, reportId)
        val missing = descriptorsLocked(folder).count { it.attachment == null && File(File(folder, BLOBS), "${it.index}.bin").isFile }
        val dropped = EvictedReport(reportId, feedbackIdLocked(reportId), attempts, missing, expired)
        runCatching { folder.deleteRecursively() }
        val why = if (expired) "queued for too long" else "outbox full"
        CatchDev.warn(
            if (attempts > 0) {
                "$why: gave up on the attachments of report $reportId (the report itself was delivered)"
            } else {
                "$why: dropped report $reportId before it could be delivered"
            },
        )
        return dropped
    }

    /**
     * Bound the outbox by BOTH a max entry count and a total byte budget (a screen recording can
     * be ~25 MB), evicting oldest-first. Identical to the Apple SDK's rule — a divergence here
     * would mean the two platforms destroy different reports on the same input.
     *
     * Two entries are never the victim: the one just enqueued (`keep`) and any entry a worker is
     * mid-delivery on. Deleting a held entry's folder out from under its worker is the worst bug
     * this queue can have — the worker finds the blob gone and the report would ship without its
     * evidence.
     *
     * **A single entry bigger than the whole byte budget is KEPT** — losing the user's report
     * because their recording was large is worse than briefly overshooting — **and it is not
     * allowed to cannibalise the others either.** When the bytes that must survive no matter what
     * (the pinned entries; or, with none pinned, the newest — the outbox never evicts its last
     * one) already exceed the budget, evicting the rest could never bring the outbox under it, so
     * the byte cap steps aside and only the count cap applies. Otherwise: evict oldest-first while
     * `count > maxEntries`, then while `totalBytes > maxBytes` and more than one entry remains.
     */
    private fun enforceCapacity(keep: String?, evicted: MutableList<EvictedReport>) {
        val headers = headersLocked().toMutableList() // oldest first; also reaps half-written entries
        fun isPinned(header: Header) = header.reportId == keep || header.reportId in held
        fun evict(index: Int) {
            evicted += dropLocked(headers.removeAt(index).reportId, expired = false)
        }

        // 1. Count cap.
        var index = 0
        while (headers.size > maxEntries && index < headers.size) {
            if (isPinned(headers[index])) {
                index += 1
                continue
            }
            evict(index)
        }

        // 2. Byte cap — but only when evicting can actually get us under it.
        val pinned = headers.filter { isPinned(it) }
        val floor = if (pinned.isEmpty()) headers.lastOrNull()?.byteCost ?: 0L else pinned.sumOf { it.byteCost }
        if (floor > maxBytes) return

        var total = headers.sumOf { it.byteCost }
        index = 0
        while (total > maxBytes && headers.size > 1 && index < headers.size) {
            if (isPinned(headers[index])) {
                index += 1
                continue
            }
            total -= headers[index].byteCost
            evict(index)
        }
    }

    internal companion object {
        const val REPORT = "report.json"
        const val BLOBS = "blobs"
        const val ATTEMPTS = "attempts"
        const val FEEDBACK_ID = "feedback-id"
        const val DESTINATION = "destination.json"

        /** A file, not a folder, at the root: the entry scan passes over files ([headersLocked]). */
        const val RETRY_AFTER = "retry-after.json"

        /** Caps: 50 entries AND 50 MB — screen recordings can be ~25 MB each. */
        const val MAX_ENTRIES = 50
        const val MAX_BYTES = 50L * 1024 * 1024

        /**
         * No entry outlives this, delivered or not: 30 days. Long enough for a month offline, and
         * well past the 7 days after which missing attachments may be given up ([OutboxDelivery]).
         */
        const val MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000

        private const val DIRECTORY = "catchdev/outbox"

        /** Keeps [purge] and [migrateLegacyDirectory] apart: one deletes what the other moves. */
        private val directoryLock = Any()

        /**
         * Default root: `<noBackupFilesDir>/catchdev/outbox`.
         *
         * **Not `filesDir`.** The outbox holds the user's unsent feedback *text*, their email,
         * screenshots of whatever screen they were on, and screen recordings. Everything under
         * `filesDir` is swept up by Android **Auto Backup** (uploaded to the user's Google Drive)
         * and by **Device-to-Device transfer** by default — so a queued report would be copied off
         * the device before it was ever delivered, and could resurface on a different phone.
         * `noBackupFilesDir` (API 21+) is excluded from both, with no manifest change and no
         * cooperation required from the host app. The Apple SDK excludes the same data with
         * `isExcludedFromBackup`.
         *
         * Internal storage, never the cache dir: the system may evict caches under disk pressure.
         */
        fun defaultDirectory(context: Context): File = File(context.noBackupFilesDir, DIRECTORY)

        /** Where SDKs before the no-backup move kept the outbox — inside the backed-up `filesDir`. */
        fun legacyDirectory(context: Context): File = File(context.filesDir, DIRECTORY)

        /**
         * Move an outbox left behind by an older SDK under [legacyDirectory] into
         * [defaultDirectory], so an upgrade neither abandons the user's queued reports nor keeps
         * backing them up. Per-entry `renameTo` (same volume ⇒ O(1)), falling back to a copy; an
         * entry that cannot be moved is left where it is rather than deleted, and the legacy root
         * is removed only once it is empty.
         *
         * Blocking disk IO: call off the main thread. Safe to call on every start — it no-ops
         * once the legacy directory is gone. Never throws.
         */
        fun migrateLegacyDirectory(context: Context) {
            synchronized(directoryLock) {
                val legacy = runCatching { legacyDirectory(context) }.getOrNull() ?: return
                if (!runCatching { legacy.isDirectory }.getOrDefault(false)) return
                val target = runCatching { defaultDirectory(context) }.getOrNull() ?: return
                runCatching { target.mkdirs() }
                for (entry in runCatching { legacy.listFiles() }.getOrNull().orEmpty()) {
                    runCatching {
                        val destination = File(target, entry.name)
                        when {
                            // Already migrated (or re-submitted): the new root wins, drop the stale copy.
                            destination.exists() -> entry.deleteRecursively()
                            entry.renameTo(destination) -> Unit
                            entry.copyRecursively(destination, overwrite = true) -> entry.deleteRecursively()
                            else -> Unit
                        }
                    }
                }
                runCatching { if (legacy.listFiles().orEmpty().isEmpty()) legacy.delete() }
            }
        }

        /**
         * Delete every queued report, attachments included, wherever an SDK version kept them —
         * [CatchDev.reset]. Nothing is delivered and nobody is told: the host asked for it.
         *
         * The backend's waits ([RETRY_AFTER]) stay, as on iOS: they answer the app's key, which
         * a sign-out doesn't change, and hold nothing of the user's.
         *
         * A delivery already in flight is not stopped: it finds its entry gone and writes nothing
         * back, though the request it had started may still arrive.
         *
         * Blocking disk IO. Never throws.
         */
        fun purge(context: Context) {
            synchronized(directoryLock) {
                val root = runCatching { defaultDirectory(context) }.getOrNull()
                for (child in runCatching { root?.listFiles() }.getOrNull().orEmpty()) {
                    if (child.name != RETRY_AFTER) runCatching { child.deleteRecursively() }
                }
                runCatching { root?.delete() } // only once it is empty: no wait was kept
                runCatching { legacyDirectory(context).deleteRecursively() }
            }
        }
    }
}

/**
 * Drains the [FeedbackOutbox]. For each entry it tries every pending attachment blob (recording
 * each one's receipt as it lands), then ALWAYS POSTs the report with every receipt so far, and
 * deletes the entry only once the delivery is complete.
 *
 * The attachment rules — the same on both native SDKs:
 *  - **Any attachment failure is retryable.** A non-2xx from the mint or the R2 PUT (403 and 413
 *    included), a network error, or unreadable bytes leaves that blob pending. There is no
 *    permanent per-attachment drop: a 4xx from R2 can be the backend's fault (a bad presigned URL)
 *    and a backend deploy fixes it, while the bytes on disk are the user's only copy.
 *  - **The report is POSTed anyway**, so its text reaches the dashboard even while R2 is broken.
 *    Every retry re-POSTs with the same `reportId`: the backend keeps the attachments it already
 *    stored and HEAD-checks only new keys. It never hands back upload URLs, so each retry mints
 *    fresh ones.
 *  - **Complete** = no blob failed AND the response either omits `attachments` (an older server)
 *    or reports at least as many stored as were listed.
 *  - **Bounded.** An incomplete delivery whose POST got a 2xx counts one attempt
 *    ([FeedbackOutbox.recordIncompleteAttempt]); offline and 5xx passes don't. The SDK gives up
 *    only when attempts >= [MAX_ATTACHMENT_ATTEMPTS] AND the report is at least [GIVE_UP_AGE_MS]
 *    old, and says so: one warning per missing attachment, then
 *    [Outcome.Rejected] with a [CatchDevAttachmentsNotDelivered].
 *  - **Backoff.** After a counted attempt, a flush leaves that entry alone until
 *    [retryDelayMs] has passed since it (60 s, doubling, at most 6 h), and moves on to the
 *    others. No timers: the next launch, reconnect or foreground past that time retries it.
 *
 * And the rule that comes before all of those: **an entry goes only to the destination it was
 * queued for** ([FeedbackOutbox.claim]). A flush under another key or endpoint leaves it queued,
 * and every flush ends by dropping what has turned [FeedbackOutbox.MAX_AGE_MS] old.
 *
 * **Never sooner than `retry-after`.** When the backend answers the report POST or the upload-URL
 * request with a 429 and a `retry-after`, nothing more goes to that destination until it has
 * passed. Every delivery asks before each request to the API ([isDeferred]): one that starts
 * inside the wait sends nothing, and one already under way stops at its next request, whoever
 * was told. The time is kept on disk ([FeedbackOutbox.deferUntil]), so a relaunch waits too, and
 * `reset()` leaves it. It is capped at [MAX_RETRY_AFTER_MS]. A missing or unparseable header asks
 * for nothing ([retryAfterMs]), and so does any status but 429, as on iOS ([waitAskedFor]).
 *
 * Blocking — always run on a background executor.
 */
internal class OutboxDelivery(
    private val outbox: FeedbackOutbox,
    private val client: FeedbackClient,
    private val uploader: AttachmentUploader,
    /** Epoch millis. Injectable so tests can walk the backoff and give-up schedules. */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** How one delivery attempt ended. Only [Delivered] and [Rejected] are final. */
    internal sealed class Outcome {
        /**
         * The backend acked the report and stored every attachment; [feedbackId] is the server's
         * id — or, if the response carried none, the report's own `reportId`. Never empty.
         */
        data class Delivered(val feedbackId: String) : Outcome()

        /**
         * Durably on disk; the backend wasn't reached (offline / 5xx / rate-limited). Retried
         * later, and a success from the user's point of view.
         */
        object Queued : Outcome()

        /**
         * The backend has the report — its text is in the dashboard as [feedbackId] — but not
         * every attachment yet. Not final: the entry stays and the next flush retries the rest.
         */
        data class AttachmentsPending(val feedbackId: String) : Outcome()

        /**
         * Final failure; the entry is gone. Either the report POST was permanently rejected (a
         * terminal 4xx; [feedbackId] is null), or the SDK gave up on attachments the backend
         * never got ([error] is a [CatchDevAttachmentsNotDelivered] and [feedbackId] is the
         * report's id on the backend).
         */
        data class Rejected(val error: Throwable, val feedbackId: String? = null) : Outcome()
    }

    /**
     * Coalesces overlapping flushes. Launch, reconnect and every foreground can all fire one, and
     * a drain of a full outbox takes minutes on a weak link — queueing a second copy of it behind
     * the first would just re-walk the entries the first is already delivering.
     */
    private val flushing = AtomicBoolean(false)

    /**
     * Deliver the entry with this id, **(re)loading it from disk**. The caller must already own
     * it ([FeedbackOutbox.hold]) and must [FeedbackOutbox.release] it afterwards.
     *
     * Loading here rather than accepting a caller-held [FeedbackOutbox.Entry] is what makes
     * "one live copy per report" enforceable: an [FeedbackOutbox.Entry] handed in from elsewhere
     * could be a stale snapshot whose `report.attachments` is missing receipts another worker
     * already wrote.
     *
     * Returns [Outcome.Queued] when the entry is no longer on disk (evicted by the caps while the
     * delivery was pending) — there is nothing to send and nothing to report as delivered.
     */
    fun deliverHeld(reportId: String, configuration: Configuration): Outcome =
        deliverIfPresent(reportId, configuration) ?: Outcome.Queued

    /**
     * [deliverHeld], but `null` — rather than [Outcome.Queued] — when there is nothing for this
     * [configuration] to send: the entry is gone from disk, or it was queued under another key or
     * endpoint. Every delivery passes through here, so that second check holds for all of them.
     */
    private fun deliverIfPresent(reportId: String, configuration: Configuration): Outcome? {
        if (!outbox.claim(reportId, configuration.destination)) return null
        val entry = outbox.entry(reportId) ?: return null
        return deliver(entry, configuration)
    }

    /**
     * Deliver every pending entry, oldest first. Stops at the first entry that stays [Queued]
     * (the backend is unreachable), but moves past one whose attachments are still pending: the
     * backend answered, and one stuck upload must not hold back every report queued after it.
     * An entry still inside its retry backoff is skipped the same way, without being touched.
     * While the backend's `retry-after` hasn't passed, it sends nothing at all.
     * Each entry is owned for the duration of its delivery, so an entry a submit is already
     * delivering is skipped rather than sent a second time.
     *
     * [FeedbackOutbox.pending] supplies the *ids* to try, never the payload to send: delivering
     * the entries ahead of it takes seconds, during which the entry can advance on disk (a
     * receipt written). Every entry is therefore re-read under its hold, via [deliverIfPresent].
     *
     * Entries queued under another key or endpoint are passed over and stay queued. Once the
     * pass is over, whatever is still there and [FeedbackOutbox.MAX_AGE_MS] old is dropped,
     * whoever it was for — after the pass, so a report that can still be delivered gets its
     * chance first. The outbox reports those itself.
     */
    fun flush(configuration: Configuration, onOutcome: (Outcome) -> Unit) {
        if (!flushing.compareAndSet(false, true)) return // a drain is already in progress
        try {
            drain(configuration, onOutcome)
            outbox.expire(clock())
        } finally {
            flushing.set(false)
        }
    }

    private fun drain(configuration: Configuration, onOutcome: (Outcome) -> Unit) {
        if (isDeferred(configuration.destination)) return // the backend asked for time: nothing goes yet
        for (queued in outbox.pending()) {
            val reportId = queued.reportId
            if (isBackingOff(reportId)) continue // its next attachment retry isn't due yet
            if (!outbox.hold(reportId)) continue // another worker owns it
            val outcome =
                try {
                    deliverIfPresent(reportId, configuration)
                } finally {
                    outbox.release(reportId)
                }
            // Gone from disk (evicted by the caps while we worked through the queue ahead of
            // it), or another configuration's to send: nothing to report either way.
            if (outcome == null) continue
            onOutcome(outcome)
            if (outcome is Outcome.Queued) return // still unreachable — don't hammer the network
        }
    }

    /**
     * Whether this entry's attachments failed recently enough that a flush should leave it alone.
     * Applies only once a POST was acked (attempts >= 1); the last counted attempt is the
     * attempts file's modification time.
     */
    private fun isBackingOff(reportId: String): Boolean {
        val attempts = outbox.incompleteAttempts(reportId)
        if (attempts < 1) return false
        val last = outbox.lastAttemptAt(reportId) ?: return false
        return clock() < last + retryDelayMs(attempts)
    }

    /**
     * Whether [destination]'s backend asked, with a 429's `retry-after`, not to be contacted yet
     * ([holds]). Asked before every request to the API, and by the send that runs when nothing
     * could be saved ([CatchDev.submit]).
     */
    internal fun isDeferred(destination: Destination): Boolean {
        val until = outbox.deferredUntil(destination) ?: return false
        return holds(until, clock())
    }

    /**
     * When [error] is a 429 with a usable `retry-after` ([waitAskedFor]), record the wait for
     * [destination] and return true: the caller then stops contacting it.
     */
    internal fun deferIfAsked(error: Throwable, destination: Destination): Boolean {
        val wait = waitAskedFor(error) ?: return false
        val now = clock()
        outbox.deferUntil(destination, now + wait, now)
        return true
    }

    /**
     * One delivery attempt: try every pending blob, POST the report, then judge completeness.
     * The rules are in the class doc.
     *
     * Only the report POST can end the report: its terminal 4xx deletes the entry. An attachment
     * failure never does, whatever its status.
     *
     * Nothing here may throw: the outbox mutators are non-throwing by contract, and the network
     * calls are caught. An [Outcome] is always returned, so the reporter's overlay always clears
     * and the host's listener always hears the final result.
     */
    private fun deliver(entry: FeedbackOutbox.Entry, configuration: Configuration): Outcome {
        val report = entry.report
        val failures = mutableListOf<Pair<FeedbackOutbox.PersistedBlob, Throwable>>()
        for (blob in entry.blobs) {
            if (!blob.file.canRead()) {
                // Gone or unreadable bytes count as "already uploaded" only with PROOF: a receipt
                // for this exact blob. Without one it is an ordinary failed blob — it stays
                // pending, and the entry can't complete without it.
                val receipt = outbox.uploadedAttachment(entry.reportId, blob.index)
                if (receipt != null) {
                    if (receipt !in report.attachments) report.attachments = report.attachments + receipt
                } else {
                    failures += blob to IOException("attachment bytes are unreadable")
                }
                continue
            }
            if (blob.file.length() == 0L) {
                // An empty file, queued by an SDK before 0.2.1 (the reporter refuses one now).
                // The backend refuses an upload of 0 bytes, so it could only be asked for until
                // the SDK gave up: it is left out for good, and the report completes without it.
                outbox.dropBlob(entry.reportId, blob.index)
                CatchDev.warn("report ${entry.reportId}: an empty ${blob.kind.wire} attachment was left out; the rest of the report is sent")
                continue
            }
            // Before every request to the API: a wait another delivery was told of since this
            // one started holds this one too. Receipts already written stay; nothing is counted.
            if (isDeferred(configuration.destination)) return Outcome.Queued
            val attachment =
                try {
                    // Streamed from the file: a 25 MB attachment is never in memory whole, on a
                    // flush that runs at launch inside the host's own heap.
                    uploader.upload(blob.file, blob.kind, blob.contentType, blob.filename, blob.annotated, configuration)
                } catch (error: Throwable) {
                    // The upload-URL request was told to wait: no more mints, and no report POST,
                    // before then.
                    if (deferIfAsked(error, configuration.destination)) return Outcome.Queued
                    failures += blob to error // any status, any network error: retry later
                    continue
                }
            // Records the receipt and drops the bytes. Non-throwing: if the receipt can't be
            // written the bytes stay, and the ref still counts for THIS attempt.
            outbox.markUploaded(entry.reportId, blob.index, attachment)
            report.attachments = report.attachments + attachment
        }

        if (isDeferred(configuration.destination)) return Outcome.Queued // the same before the report
        val sent =
            try {
                client.sendBlocking(report, configuration)
            } catch (error: Throwable) {
                deferIfAsked(error, configuration.destination) // a 429's retry-after holds every entry back
                if (isPermanent(error)) {
                    // The backend's permanent "no" to the report itself (bad key, malformed) —
                    // retrying forever is pointless, so the entry goes.
                    outbox.remove(entry.reportId)
                    return Outcome.Rejected(error)
                }
                // Offline / 5xx / rate-limited: keep everything, count nothing, retry later.
                return Outcome.Queued
            }
        // A 2xx with no id in the body is still a delivery; hand the host the stable reportId
        // rather than an empty string it can't do anything with.
        val feedbackId = sent.id.ifEmpty { entry.reportId }
        val listed = report.attachments.size
        val unstored = sent.attachmentsStored?.let { (listed - it).coerceAtLeast(0) } ?: 0
        if (failures.isEmpty() && unstored == 0) {
            outbox.remove(entry.reportId) // ACK-THEN-DELETE, attachments included
            return Outcome.Delivered(feedbackId)
        }

        val attempts = outbox.recordIncompleteAttempt(entry.reportId, feedbackId, at = clock())
        val missing = failures.size + unstored
        if (!shouldGiveUp(attempts, report.time, clock())) {
            CatchDev.log("report ${entry.reportId}: $missing attachment(s) still missing after attempt $attempts — retrying later")
            return Outcome.AttachmentsPending(feedbackId)
        }
        // Give up — loudly, one line per attachment, even with debug logging off.
        for ((blob, error) in failures) {
            CatchDev.warn(
                "gave up on ${blob.kind.wire} attachment ${blob.index} of report ${entry.reportId} " +
                    "after $attempts attempts: ${failureKind(error)}",
            )
        }
        repeat(unstored) {
            CatchDev.warn(
                "gave up on an attachment of report ${entry.reportId} that the server did not store " +
                    "($listed listed, ${sent.attachmentsStored} stored) after $attempts attempts",
            )
        }
        outbox.remove(entry.reportId)
        return Outcome.Rejected(
            CatchDevAttachmentsNotDelivered(entry.reportId, missing, failures.firstOrNull()?.second),
            feedbackId,
        )
    }

    internal companion object {
        /** Attempts that reached the backend before missing attachments may be given up... */
        const val MAX_ATTACHMENT_ATTEMPTS = 5

        /**
         * ...and how old the report must be, by its own `time`. Both must hold, so a burst of
         * foregrounds during a short R2 outage can't use up the attempts.
         */
        const val GIVE_UP_AGE_MS = 7L * 24 * 60 * 60 * 1000

        /** Backoff between attachment retries: 60 s after the first counted attempt... */
        const val RETRY_BASE_MS = 60_000L

        /** ...doubling each time, up to 6 h. */
        const val RETRY_MAX_MS = 6L * 60 * 60 * 1000

        /** min(60 s × 2^(attempts−1), 6 h) — how long after a counted attempt the next one may run. */
        fun retryDelayMs(attempts: Int): Long {
            val doublings = (attempts - 1).coerceIn(0, 20) // 2^20 minutes is far past the cap
            return minOf(RETRY_BASE_MS shl doublings, RETRY_MAX_MS)
        }

        /**
         * The longest `retry-after` the SDK obeys: an hour. The backend's limits are per minute
         * and it asks for 60 s, so this leaves it sixty times that to ask for. A broken or
         * hostile answer (`retry-after: 99999999`) then holds the queue back for an hour, not for
         * days, and loses nothing: the reports wait on disk, and the 30-day expiry is far off.
         */
        const val MAX_RETRY_AFTER_MS = 60L * 60 * 1000

        /**
         * How much further than [MAX_RETRY_AFTER_MS] ahead a recorded wait may end and still
         * hold: a minute. No wait is recorded longer than the cap, so one that ends further ahead
         * was recorded while the device clock was ahead, and isn't obeyed. The minute keeps a
         * capped wait from being read that way when the clock steps back a little afterwards (an
         * NTP correction).
         */
        const val CLOCK_STEP_MARGIN_MS = 60_000L

        /**
         * Whether a wait recorded to end at [until] still holds at [now]: it hasn't ended, and it
         * ends no further ahead than a wait can be ([MAX_RETRY_AFTER_MS] and
         * [CLOCK_STEP_MARGIN_MS]). One further ahead never holds, so a clock that was set back,
         * or was ahead when the wait was recorded, can't stretch it past that.
         */
        fun holds(until: Long, now: Long): Boolean =
            now < until && until - now <= MAX_RETRY_AFTER_MS + CLOCK_STEP_MARGIN_MS

        /**
         * The wait a failed API request asks for: a 429's `retry-after` ([retryAfterMs]). Any other
         * status asks for none, as on iOS: a `retry-after` on a 503 would be a proxy's, and the
         * request is retried as before, on the next launch, reconnect or foreground.
         */
        fun waitAskedFor(error: Throwable): Long? {
            val refusal = error as? CatchDevError.Server ?: return null
            return if (refusal.status == 429) retryAfterMs(refusal.retryAfter) else null
        }

        /**
         * How long a `retry-after` asks the SDK to wait, at most [MAX_RETRY_AFTER_MS]; null when
         * it asks for nothing: no header, 0, or anything but a whole number of seconds. The
         * backend sends seconds, so the HTTP-date form is passed over like any other text, and
         * the report is retried as before, on the next launch, reconnect or foreground.
         */
        fun retryAfterMs(header: String?): Long? {
            val text = header?.trim().orEmpty()
            if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
            // More digits than a Long holds is as absurd as any other huge number: the cap.
            val seconds = text.toLongOrNull() ?: Long.MAX_VALUE
            if (seconds == 0L) return null
            return minOf(seconds, MAX_RETRY_AFTER_MS / 1000) * 1000
        }

        /**
         * The 4xx codes that mean "not now", not "no": a rate limit (429 — which our own
         * back-to-back reconnect flush can provoke; its `retry-after` says when, see
         * [retryAfterMs]), a request timeout (408), 425 Too Early, and 407 Proxy Authentication
         * Required (an intercepting proxy's verdict, never our backend's). Deleting a durable
         * entry on one of these would destroy a report — and the user's attachment bytes with
         * it — that the backend never even saw.
         */
        private val RETRYABLE_STATUSES = setOf(407, 408, 425, 429)

        /**
         * For the REPORT POST only: a 4xx is the server's permanent "no" — except
         * [RETRYABLE_STATUSES]. 5xx and transport errors are always retryable. (Attachment hops
         * are always retryable; see the class doc.)
         */
        fun isPermanent(error: Throwable): Boolean =
            error is CatchDevError.Server &&
                error.status in 400..499 &&
                error.status !in RETRYABLE_STATUSES

        /**
         * Whether an incomplete delivery may stop retrying. A `time` that doesn't parse can't
         * prove the report is young, so only the attempt count applies to it.
         */
        fun shouldGiveUp(attempts: Int, reportTime: String, now: Long = System.currentTimeMillis()): Boolean {
            if (attempts < MAX_ATTACHMENT_ATTEMPTS) return false
            val sentAt = Timestamps.parse(reportTime) ?: return true
            return now - sentAt >= GIVE_UP_AGE_MS
        }
    }
}
