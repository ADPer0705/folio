package io.github.localfiles.app.core.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Target-resolution thumbnail loader. Never decodes full 48 MP bitmaps into memory.
 */
class DownsampledThumbnailLoader(private val context: Context) {

    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    suspend fun loadThumbnail(contentUri: String, targetPx: Int = 256): Bitmap? = withContext(Dispatchers.IO) {
        val key = "$contentUri#$targetPx"
        cache.get(key)?.let { return@withContext it }

        val uri = Uri.parse(contentUri)
        val bitmap = try {
            if (uri.scheme == "content") {
                context.contentResolver.loadThumbnail(uri, Size(targetPx, targetPx), null)
            } else if (uri.scheme == "file" && uri.path != null) {
                decodeFileSampled(File(uri.path!!), targetPx)
            } else null
        } catch (_: Exception) {
            null
        }

        if (bitmap != null) {
            cache.put(key, bitmap)
        }
        bitmap
    }

    fun evictAll() {
        cache.evictAll()
    }

    private fun decodeFileSampled(file: File, reqSize: Int): Bitmap? {
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while ((bounds.outWidth / sample) > reqSize * 2 && (bounds.outHeight / sample) > reqSize * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }
}
