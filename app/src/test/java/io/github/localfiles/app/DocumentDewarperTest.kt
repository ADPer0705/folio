package io.github.localfiles.app

import io.github.localfiles.app.core.scanner.DocumentDewarper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DocumentDewarperTest {

    @Test
    fun homographyMapsQuadCornersAccuratelyAndShadowCleanIsolatesInk() {
        val quad = arrayOf(
            DocumentDewarper.Point2D(12.0, 16.0),
            DocumentDewarper.Point2D(184.0, 24.0),
            DocumentDewarper.Point2D(192.0, 176.0),
            DocumentDewarper.Point2D(8.0, 160.0)
        )
        val dst = arrayOf(
            DocumentDewarper.Point2D(0.0, 0.0),
            DocumentDewarper.Point2D(99.0, 0.0),
            DocumentDewarper.Point2D(99.0, 79.0),
            DocumentDewarper.Point2D(0.0, 79.0)
        )
        val h = DocumentDewarper.computeHomography(quad, dst)
        assertNotNull(h)
        for (i in 0 until 4) {
            val projected = DocumentDewarper.projectPoint(h!!, dst[i].x, dst[i].y)!!
            assertTrue(abs(projected.x - quad[i].x) < 1e-4)
            assertTrue(abs(projected.y - quad[i].y) < 1e-4)
        }

        val w = 64
        val hImg = 64
        val img = ByteArray(w * hImg) { idx ->
            val x = idx % w
            val y = idx / w
            val bg = 110 + (x * 120) / w
            if (x in 26..36 && y in 16..48) 30.toByte() else bg.toByte()
        }
        val warped = DocumentDewarper.warpPerspectiveGray(
            img,
            w,
            hImg,
            arrayOf(
                DocumentDewarper.Point2D(0.0, 0.0),
                DocumentDewarper.Point2D(63.0, 0.0),
                DocumentDewarper.Point2D(63.0, 63.0),
                DocumentDewarper.Point2D(0.0, 63.0)
            ),
            64,
            64
        )
        val cleaned = DocumentDewarper.adaptiveShadowClean(warped, 64, 64, radius = 8, k = 0.25f)
        assertEquals(0, cleaned[32 * 64 + 31].toInt() and 0xFF)
        assertEquals(255, cleaned[32 * 64 + 5].toInt() and 0xFF)
        assertEquals(255, cleaned[32 * 64 + 58].toInt() and 0xFF)
    }
}
