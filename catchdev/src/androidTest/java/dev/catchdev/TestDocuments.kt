package dev.catchdev

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

/**
 * Documents for the reporter's Attach tool, served the way a document provider serves them: a
 * name, a size, a type and the bytes. The system picker is another app's screen, so a test answers
 * the picker's request with one of these instead (see `ReporterActivityTest`). Test APK only.
 */
class TestDocuments : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? {
        val document = documents[uri] ?: return null
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any>(document.name, document.file.length()))
        }
    }

    override fun getType(uri: Uri): String? = documents[uri]?.type

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val document = documents[uri] ?: throw FileNotFoundException("no such document")
        return ParcelFileDescriptor.open(document.file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0

    private class Document(val name: String, val type: String, val file: File)

    companion object {
        /** Declared in the androidTest manifest. */
        private const val AUTHORITY = "dev.catchdev.test.documents"

        private val documents = ConcurrentHashMap<Uri, Document>()

        /** Serve [bytes] as a document called [name]; returns its `content://` address. */
        fun add(context: Context, name: String, type: String, bytes: ByteArray): Uri {
            val id = documents.size
            val file = File(File(context.cacheDir, "test-documents").apply { mkdirs() }, "$id")
            file.writeBytes(bytes)
            val uri = Uri.parse("content://$AUTHORITY/document/$id")
            documents[uri] = Document(name, type, file)
            return uri
        }
    }
}
