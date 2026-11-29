package io.github.localfiles.app.core.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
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
            when {
                uri.scheme == "content" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                    context.contentResolver.loadThumbnail(uri, Size(targetPx, targetPx), null)
                uri.scheme == "content" ->
                    decodeContentSampled(uri, targetPx)
                uri.scheme == "file" && uri.path != null ->
                    decodeFileSampled(File(uri.path!!), targetPx)
                else -> null
            }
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

    private fun decodeContentSampled(uri: Uri, reqSize: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, reqSize)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun decodeFileSampled(file: File, reqSize: Int): Bitmap? {
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, reqSize)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun computeInSampleSize(width: Int, height: Int, reqSize: Int): Int {
        var sample = 1
        while ((width / sample) > reqSize * 2 && (height / sample) > reqSize * 2) {
            sample *= 2
        }
        return sample
    }
}
