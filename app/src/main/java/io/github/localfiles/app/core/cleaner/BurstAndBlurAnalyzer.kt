package io.github.localfiles.app.core.cleaner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import io.github.localfiles.app.core.database.FileCatalogRepository
import io.github.localfiles.app.core.model.FileNode
import io.github.localfiles.app.core.storage.DownsampledThumbnailLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Classical CV Burst Stack & Blur Quality Analyzer.
 * Bit-compatible with `native/rust-core/src/media_metrics.rs`.
 */
object BurstAndBlurAnalyzer {

    data class PhotoMetric(
        val file: FileNode,
        val phash64: Long,
        val blurScore: Double,
        val timestampMs: Long
    )

    data class BurstStack(
        val bestPhoto: PhotoMetric,
        val redundantPhotos: List<PhotoMetric>,
        val recoverableBytes: Long
    )

    fun dhash64From9x8(gray9x8: ByteArray): Long {
        require(gray9x8.size >= 72) { "Expected at least 72 bytes (9x8 grayscale)" }
        var hash = 0L
        var bit = 0
        for (y in 0 until 8) {
            val row = y * 9
            for (x in 0 until 8) {
                val left = gray9x8[row + x].toInt() and 0xFF
                val right = gray9x8[row + x + 1].toInt() and 0xFF
                if (left > right) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash
    }

    fun hamming64(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun laplacianVariance(gray: ByteArray, width: Int, height: Int): Double {
        if (width < 3 || height < 3 || gray.size < width * height) return 0.0
        val count = ((width - 2) * (height - 2)).toDouble()
        var sum = 0.0
        var sumSq = 0.0

        for (y in 1 until (height - 1)) {
            val row = y * width
            for (x in 1 until (width - 1)) {
                val center = (gray[row + x].toInt() and 0xFF).toDouble()
                val lap = (gray[row - width + x].toInt() and 0xFF) +
                    (gray[row + width + x].toInt() and 0xFF) +
                    (gray[row + x - 1].toInt() and 0xFF) +
                    (gray[row + x + 1].toInt() and 0xFF) -
                    4.0 * center
                sum += lap
                sumSq += lap * lap
            }
        }
        val mean = sum / count
        return (sumSq / count) - (mean * mean)
    }

    fun groupBursts(
        items: List<PhotoMetric>,
        maxDeltaMs: Long = 4_000L,
        maxHamming: Int = 6
    ): List<BurstStack> {
        if (items.size < 2) return emptyList()
        val sorted = items.sortedBy { it.timestampMs }
        val groups = ArrayList<MutableList<PhotoMetric>>()

        for (item in sorted) {
            val current = groups.lastOrNull()
            if (current != null) {
                val anchor = current.first()
                if (kotlin.math.abs(item.timestampMs - anchor.timestampMs) <= maxDeltaMs &&
                    hamming64(item.phash64, anchor.phash64) <= maxHamming
                ) {
                    current.add(item)
                    continue
                }
            }
            groups.add(mutableListOf(item))
        }

        return groups
            .filter { it.size > 1 }
            .map { stack ->
                val best = stack.maxBy { it.blurScore }
                val redundant = stack.filter { it.file.id != best.file.id || it !== best }
                BurstStack(
                    bestPhoto = best,
                    redundantPhotos = redundant,
                    recoverableBytes = redundant.sumOf { it.file.sizeBytes }
                )
            }
    }

    fun findBlurryPhotos(items: List<PhotoMetric>, blurThreshold: Double = 85.0): List<PhotoMetric> {
        return items.filter { it.blurScore < blurThreshold }.sortedBy { it.blurScore }
    }

    suspend fun analyzeImages(
        context: Context,
        nodes: List<FileNode>,
        repository: FileCatalogRepository,
        thumbnailLoader: DownsampledThumbnailLoader,
        limit: Int = 150
    ): List<PhotoMetric> = withContext(Dispatchers.IO) {
        val photos = nodes
            .filter { it.mimeType.startsWith("image/") && !it.isVaulted }
            .take(limit)

        val metrics = ArrayList<PhotoMetric>(photos.size)
        for (node in photos) {
            val existingHash = node.phash64
            val existingBlur = node.blurScore
            val ts = node.dateTakenMs ?: (node.dateModifiedSec * 1000L)
            if (existingHash != null && existingBlur != null) {
                metrics += PhotoMetric(node, existingHash, existingBlur.toDouble(), ts)
                continue
            }

            val bmp = thumbnailLoader.loadThumbnail(node.contentUri, targetPx = 128) ?: continue
            val scaledBlur = Bitmap.createScaledBitmap(bmp, 64, 64, true)
            val blurGray = bitmapToGray(scaledBlur)
            val blurScore = laplacianVariance(blurGray, 64, 64)

            val scaledHash = Bitmap.createScaledBitmap(bmp, 9, 8, true)
            val hashGray = bitmapToGray(scaledHash)
            val phash = dhash64From9x8(hashGray)

            if (scaledBlur !== bmp) scaledBlur.recycle()
            if (scaledHash !== bmp) scaledHash.recycle()

            if (node.id > 0L) {
                repository.updateMediaMetrics(node.id, phash, blurScore.toFloat())
            }
            metrics += PhotoMetric(
                file = node.copy(phash64 = phash, blurScore = blurScore.toFloat()),
                phash64 = phash,
                blurScore = blurScore,
                timestampMs = ts
            )
        }
        metrics
    }

    private fun bitmapToGray(bmp: Bitmap): ByteArray {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = ByteArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            val luma = (77 * r + 150 * g + 29 * b) shr 8
            out[i] = luma.toByte()
        }
        return out
    }
}
