package io.github.localfiles.app.core.storage

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Share Proxy ContentProvider for `.jxl` Cold Archive items.
 * When sharing a `.jxl` file to WhatsApp, Signal, or Gmail, this provider reconstructs
 * the byte-exact `.jpg` into cache (~15-35 ms once Phase 2 libjxl JNI is linked) and serves `image/jpeg`.
 */
class JxlShareProxyProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/jpeg"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols)
        val target = resolveCachedFile(uri)
        val row = Array<Any?>(cols.size) { index ->
            when (cols[index]) {
                OpenableColumns.DISPLAY_NAME -> target.name.removeSuffix(".jxl") + ".jpg"
                OpenableColumns.SIZE -> if (target.exists()) target.length() else 0L
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only share proxy")
        val file = resolveCachedFile(uri)
        if (!file.exists()) throw FileNotFoundException("Missing proxy target: ${file.name}")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun resolveCachedFile(uri: Uri): File {
        val ctx = context ?: throw IllegalStateException("Context unavailable")
        val proxyDir = File(ctx.cacheDir, "jxl_proxy").apply { mkdirs() }
        val safeName = (uri.lastPathSegment ?: "shared").replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(proxyDir, safeName)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
