package io.github.localfiles.app

import io.github.localfiles.app.core.cleaner.BurstAndBlurAnalyzer
import io.github.localfiles.app.core.model.FileNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BurstAndBlurAnalyzerTest {

    private fun node(id: Long, size: Long) = FileNode(
        id = id,
        contentUri = "content://media/external/images/media/$id",
        relPath = "DCIM/Camera/",
        displayName = "IMG_$id.jpg",
        mimeType = "image/jpeg",
        sizeBytes = size,
        dateModifiedSec = 1_700_000_000L
    )

    @Test
    fun selectsSharpestFrameAsBestInBurstAndSeparatesBlurryFrames() {
        val flat = ByteArray(32 * 32) { 120.toByte() }
        val sharp = ByteArray(32 * 32) { idx ->
            val x = idx % 32
            val y = idx / 32
            if ((x + y) % 2 == 0) 240.toByte() else 10.toByte()
        }
        assertTrue(BurstAndBlurAnalyzer.laplacianVariance(flat, 32, 32) < 1.0)
        assertTrue(BurstAndBlurAnalyzer.laplacianVariance(sharp, 32, 32) > 50_000.0)

        val h1 = BurstAndBlurAnalyzer.dhash64From9x8(ByteArray(72) { (it * 3).toByte() })
        val h2 = h1 xor 0b101L // 2 bits apart
        val h3 = h1.inv() // 64 bits apart

        val metrics = listOf(
            BurstAndBlurAnalyzer.PhotoMetric(node(1, 3_000_000L), h1, blurScore = 40.0, timestampMs = 10_000L),
            BurstAndBlurAnalyzer.PhotoMetric(node(2, 3_200_000L), h2, blurScore = 420.0, timestampMs = 11_500L),
            BurstAndBlurAnalyzer.PhotoMetric(node(3, 2_800_000L), h3, blurScore = 300.0, timestampMs = 12_000L)
        )

        val bursts = BurstAndBlurAnalyzer.groupBursts(metrics, maxDeltaMs = 4_000L, maxHamming = 6)
        assertEquals(1, bursts.size)
        assertEquals(2L, bursts.first().bestPhoto.file.id)
        assertEquals(listOf(1L), bursts.first().redundantPhotos.map { it.file.id })
        assertEquals(3_000_000L, bursts.first().recoverableBytes)

        val blurry = BurstAndBlurAnalyzer.findBlurryPhotos(metrics, blurThreshold = 85.0)
        assertEquals(listOf(1L), blurry.map { it.file.id })
    }
}
