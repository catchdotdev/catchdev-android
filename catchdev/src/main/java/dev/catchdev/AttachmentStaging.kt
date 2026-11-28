package dev.catchdev

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.UUID

/**
 * Where a file the user attaches waits until Send: on disk, not in memory. An attachment can be
 * 25 MB and a report can carry ten, which is more than many apps' whole heap.
 *
 * `<noBackupFilesDir>/catchdev/staging/<reporter id>/<random name>` — beside the outbox and, like
 * it, outside Auto Backup and Device-to-Device transfer. Each open reporter has its own folder
 * and deletes it when it closes; [reap] removes the folders of reporters that never got to,
 * because the process died first.
 */
internal object AttachmentStaging {
    private const val DIRECTORY = "catchdev/staging"

    /**
     * How long a folder must sit untouched before `start()` may take it. Apps call `start()` in
     * `Application.onCreate`, which runs in every process of a multi-process app, and [open] only
     * knows the reporters of its own process: a secondary process starting up must not delete
     * what a reporter open in the main process has staged.
     */
    const val ABANDONED_AFTER_MS = 24L * 60 * 60 * 1000

    /** Reporters open in this process, whose folders are therefore in use. */
    private val open = mutableSetOf<String>()

    fun root(context: Context): File = File(context.noBackupFilesDir, DIRECTORY)

    /** A reporter opened. Its folder appears with its first file. */
    fun opened(reporterId: String) {
        synchronized(open) { open.add(reporterId) }
    }

    /**
     * A reporter closed: whatever it staged has been copied into the outbox, or was abandoned
     * with the report. Blocking disk IO; never throws.
     */
    fun closed(context: Context, reporterId: String) {
        synchronized(open) { open.remove(reporterId) }
        runCatching { File(root(context), reporterId).deleteRecursively() }
    }

    /** A new, not yet existing file in this reporter's folder. */
    fun newFile(context: Context, reporterId: String): File {
        val folder = File(root(context), reporterId)
        folder.mkdirs()
        return File(folder, UUID.randomUUID().toString())
    }

    /**
     * Delete what reporters that are no longer open left behind: every folder untouched for
     * [minAgeMs] that no reporter in this process has open. [CatchDev.reset] passes 0, so a
     * sign-out takes them all. Blocking disk IO; never throws.
     */
    fun reap(context: Context, minAgeMs: Long = ABANDONED_AFTER_MS) {
        val folders = runCatching { root(context).listFiles() }.getOrNull() ?: return
        val now = System.currentTimeMillis()
        for (folder in folders) {
            if (synchronized(open) { folder.name in open }) continue
            if (minAgeMs > 0 && now - lastTouched(folder) < minAgeMs) continue
            runCatching { folder.deleteRecursively() }
        }
    }

    /**
     * The newest modification time of a folder and the files in it. Adding or removing a file
     * changes the folder's own time; writing into one changes only the file's. A time that can't
     * be read counts as now: deleting a reporter's files is the worse mistake.
     */
    private fun lastTouched(folder: File): Long =
        runCatching { (folder.listFiles().orEmpty().map { it.lastModified() } + folder.lastModified()).max() }
            .getOrDefault(System.currentTimeMillis())

    /**
     * Copy [input] into [target] through a small buffer. Returns false, and leaves no file, when
     * [input] holds more than [limit] bytes: a content provider may report no size, or the wrong
     * one, so the limit is enforced on what actually arrives. Throws, and leaves no file, when
     * reading or writing fails.
     */
    fun copyCapped(input: InputStream, target: File, limit: Long): Boolean {
        var total = 0L
        try {
            target.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (total <= limit) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total <= limit) out.write(buffer, 0, read)
                }
            }
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
        if (total > limit) target.delete()
        return total <= limit
    }
}
