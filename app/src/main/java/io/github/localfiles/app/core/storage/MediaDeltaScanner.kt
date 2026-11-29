package io.github.localfiles.app.core.storage

import android.content.ContentUris
import android.content.Context
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import io.github.localfiles.app.core.database.FileCatalogRepository
import io.github.localfiles.app.core.model.FileNode
import io.github.localfiles.app.core.model.IndexFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * Lane 0 Instant Metadata Delta Scanner:
 * - Uses MediaStore.GENERATION_MODIFIED on API 30+ for O(deltas) incremental updates.
 * - Falls back to composite (date_modified, _size, _id) diff on API 29.
 * - Supplements with direct filesystem walk across non-media directories when All Files Access is granted.
 */
class MediaDeltaScanner(
    private val context: Context,
    private val repository: FileCatalogRepository
) {
    suspend fun syncLane0Deltas(limit: Int = 5000): Int = withContext(Dispatchers.IO) {
        val batch = ArrayList<FileNode>(256)
        var syncedCount = 0

        val lastGen = repository.getCheckpoint(KEY_LAST_GEN)?.toLongOrNull() ?: 0L
        var maxGenSeen = lastGen

        val collection = MediaStore.Files.getContentUri("external")
        val projection = buildList {
            add(MediaStore.Files.FileColumns._ID)
            add(MediaStore.Files.FileColumns.DISPLAY_NAME)
            add(MediaStore.Files.FileColumns.MIME_TYPE)
            add(MediaStore.Files.FileColumns.SIZE)
            add(MediaStore.Files.FileColumns.DATE_MODIFIED)
            add(MediaStore.MediaColumns.DATE_TAKEN)
            add(MediaStore.Files.FileColumns.RELATIVE_PATH)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(MediaStore.MediaColumns.GENERATION_MODIFIED)
            }
        }.toTypedArray()

        val selection: String?
        val selectionArgs: Array<String>?
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lastGen > 0L) {
            selection = "${MediaStore.MediaColumns.GENERATION_MODIFIED} > ? AND ${MediaStore.Files.FileColumns.SIZE} > 0"
            selectionArgs = arrayOf(lastGen.toString())
        } else {
            selection = "${MediaStore.Files.FileColumns.SIZE} > 0"
            selectionArgs = null
        }

        try {
            context.contentResolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
                val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
                val mtimeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED)
                val takenIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                val relIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.RELATIVE_PATH)
                val genIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED)
                } else -1

                while (cursor.moveToNext() && syncedCount < limit) {
                    val id = cursor.getLong(idIdx)
                    val name = cursor.getString(nameIdx) ?: continue
                    val rawMime = cursor.getString(mimeIdx)
                    // Directories in MediaStore.Files have NULL mime_type; skip directory entries
                    if (rawMime == null && !name.contains('.')) continue
                    val mime = rawMime ?: guessMime(name)
                    if (mime == "vnd.android.document/directory") continue
                    val size = cursor.getLong(sizeIdx)
                    val mtime = cursor.getLong(mtimeIdx)
                    val taken = if (takenIdx >= 0 && !cursor.isNull(takenIdx)) cursor.getLong(takenIdx) else null
                    val rel = if (relIdx >= 0) cursor.getString(relIdx) ?: "" else ""
                    if (genIdx >= 0 && !cursor.isNull(genIdx)) {
                        val g = cursor.getLong(genIdx)
                        if (g > maxGenSeen) maxGenSeen = g
                    }

                    val uri = ContentUris.withAppendedId(collection, id)
                    val (latE5, lonE5, city) = if (mime.startsWith("image/jpeg") && syncedCount < 250) {
                        extractExifGeo(uri)
                    } else Triple(null, null, null)

                    batch += FileNode(
                        mediaStoreId = id,
                        contentUri = uri.toString(),
                        relPath = rel,
                        displayName = name,
                        mimeType = mime,
                        sizeBytes = size,
                        dateModifiedSec = mtime,
                        dateTakenMs = taken,
                        latE5 = latE5,
                        lonE5 = lonE5,
                        cityName = city,
                        indexFlags = IndexFlags.LANE_0_METADATA
                    )
                    syncedCount++
                    if (batch.size >= 200) {
                        repository.upsertLane0Batch(batch)
                        batch.clear()
                    }
                }
            }
        } catch (_: Exception) {
            // Permission not yet granted or OEM MediaStore quirk on cold start
        }

        if (batch.isNotEmpty()) {
            repository.upsertLane0Batch(batch)
            batch.clear()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && maxGenSeen > lastGen) {
            repository.setCheckpoint(KEY_LAST_GEN, maxGenSeen.toString())
        }

        if (StoragePermissionHelper.hasAllFilesAccess()) {
            syncedCount += scanNonMediaDirectories(limit = 500)
        }
        syncedCount
    }

    private fun scanNonMediaDirectories(limit: Int): Int {
        val root = Environment.getExternalStorageDirectory() ?: return 0
        val targets = listOf("Documents", "Download", "Downloads").map { File(root, it) }.filter { it.isDirectory }
        val batch = ArrayList<FileNode>(128)
        var count = 0
        for (dir in targets) {
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (count >= limit) break
                if (!file.isFile || file.name.startsWith(".")) continue
                val rel = file.parentFile?.relativeToOrSelf(root)?.path?.let { "$it/" } ?: ""
                batch += FileNode(
                    contentUri = Uri.fromFile(file).toString(),
                    relPath = rel,
                    displayName = file.name,
                    mimeType = guessMime(file.name),
                    sizeBytes = file.length(),
                    dateModifiedSec = file.lastModified() / 1000L,
                    indexFlags = IndexFlags.LANE_0_METADATA
                )
                count++
                if (batch.size >= 128) {
                    repository.upsertLane0Batch(batch)
                    batch.clear()
                }
            }
        }
        if (batch.isNotEmpty()) repository.upsertLane0Batch(batch)
        return count
    }

    private fun extractExifGeo(uri: Uri): Triple<Int?, Int?, String?> {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                val latLong = FloatArray(2)
                if (exif.getLatLong(latLong)) {
                    val lat = latLong[0].toDouble()
                    val lon = latLong[1].toDouble()
                    Triple(
                        (lat * 100_000.0).roundToInt(),
                        (lon * 100_000.0).roundToInt(),
                        OfflineCityLookup.nearestCity(lat, lon)
                    )
                } else Triple(null, null, null)
            } ?: Triple(null, null, null)
        } catch (_: Exception) {
            Triple(null, null, null)
        }
    }

    fun listDirectory(dir: File): List<File> {
        val children = dir.listFiles() ?: return emptyList()
        return children
            .filter { !it.name.startsWith(".") }
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    companion object {
        private const val KEY_LAST_GEN = "mediastore_last_gen_modified"

        fun guessMime(fileName: String): String {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: when (ext) {
                    "apk" -> "application/vnd.android.package-archive"
                    "jxl" -> "image/jxl"
                    "zst" -> "application/zstd"
                    "md" -> "text/markdown"
                    else -> "application/octet-stream"
                }
        }
    }
}
