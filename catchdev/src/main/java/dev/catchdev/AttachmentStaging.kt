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

    /** Delete what reporters that are no longer open left behind. Blocking disk IO; never throws. */
    fun reap(context: Context) {
        val folders = runCatching { root(context).listFiles() }.getOrNull() ?: return
        for (folder in folders) {
            if (synchronized(open) { folder.name in open }) continue
            runCatching { folder.deleteRecursively() }
        }
    }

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
