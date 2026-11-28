package io.github.localfiles.app.core.scanner

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure-Kotlin Document Dewarp & Shadow Removal engine mirroring `native/rust-core/src/doc_scanner.rs`.
 */
object DocumentDewarper {

    data class Point2D(val x: Double, val y: Double)

    fun computeHomography(src: Array<Point2D>, dst: Array<Point2D>): DoubleArray? {
        require(src.size == 4 && dst.size == 4) { "Expected exactly 4 corner correspondences" }
        val a = Array(8) { DoubleArray(9) }
        for (i in 0 until 4) {
            val x = dst[i].x
            val y = dst[i].y
            val u = src[i].x
            val v = src[i].y
            val r0 = i * 2
            a[r0] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
            a[r0 + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
        }

        for (col in 0 until 8) {
            var pivot = col
            var maxVal = abs(a[col][col])
            for (row in (col + 1) until 8) {
                val v = abs(a[row][col])
                if (v > maxVal) {
                    maxVal = v
                    pivot = row
                }
            }
            if (maxVal < 1e-12) return null
            if (pivot != col) {
                val tmp = a[col]
                a[col] = a[pivot]
                a[pivot] = tmp
            }
            val diag = a[col][col]
            for (c in col until 9) a[col][c] /= diag
            for (row in 0 until 8) {
                if (row == col) continue
                val factor = a[row][col]
                if (abs(factor) < 1e-15) continue
                for (c in col until 9) a[row][c] -= factor * a[col][c]
            }
        }
        return doubleArrayOf(
            a[0][8], a[1][8], a[2][8],
            a[3][8], a[4][8], a[5][8],
            a[6][8], a[7][8], 1.0
        )
    }

    fun projectPoint(h: DoubleArray, x: Double, y: Double): Point2D? {
        val denom = h[6] * x + h[7] * y + h[8]
        if (abs(denom) < 1e-12) return null
        return Point2D(
            x = (h[0] * x + h[1] * y + h[2]) / denom,
            y = (h[3] * x + h[4] * y + h[5]) / denom
        )
    }

    fun warpPerspectiveGray(
        src: ByteArray,
        srcW: Int,
        srcH: Int,
        quad: Array<Point2D>,
        dstW: Int,
        dstH: Int
    ): ByteArray {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0 || src.size < srcW * srcH) {
            return ByteArray(0)
        }
        val dstCorners = arrayOf(
            Point2D(0.0, 0.0),
            Point2D((dstW - 1).toDouble(), 0.0),
            Point2D((dstW - 1).toDouble(), (dstH - 1).toDouble()),
            Point2D(0.0, (dstH - 1).toDouble())
        )
        val h = computeHomography(quad, dstCorners) ?: return ByteArray(0)
        val out = ByteArray(dstW * dstH) { 255.toByte() }

        for (dy in 0 until dstH) {
            for (dx in 0 until dstW) {
                val p = projectPoint(h, dx.toDouble(), dy.toDouble()) ?: continue
                if (p.x >= 0.0 && p.y >= 0.0 && p.x <= (srcW - 1) && p.y <= (srcH - 1)) {
                    val x0 = p.x.toInt()
                    val y0 = p.y.toInt()
                    val x1 = minOf(x0 + 1, srcW - 1)
                    val y1 = minOf(y0 + 1, srcH - 1)
                    val fx = p.x - x0
                    val fy = p.y - y0

                    val v00 = (src[y0 * srcW + x0].toInt() and 0xFF).toDouble()
                    val v10 = (src[y0 * srcW + x1].toInt() and 0xFF).toDouble()
                    val v01 = (src[y1 * srcW + x0].toInt() and 0xFF).toDouble()
                    val v11 = (src[y1 * srcW + x1].toInt() and 0xFF).toDouble()

                    val top = v00 + fx * (v10 - v00)
                    val bot = v01 + fx * (v11 - v01)
                    val value = (top + fy * (bot - top)).toInt().coerceIn(0, 255)
                    out[dy * dstW + dx] = value.toByte()
                }
            }
        }
        return out
    }

    fun adaptiveShadowClean(gray: ByteArray, w: Int, h: Int, radius: Int = 12, k: Float = 0.25f): ByteArray {
        if (w <= 0 || h <= 0 || gray.size < w * h) return ByteArray(0)
        val stride = w + 1
        val sum = LongArray((w + 1) * (h + 1))
        val sumSq = LongArray((w + 1) * (h + 1))

        for (y in 0 until h) {
            var rowS = 0L
            var rowSq = 0L
            for (x in 0 until w) {
                val v = (gray[y * w + x].toInt() and 0xFF).toLong()
                rowS += v
                rowSq += v * v
                val idx = (y + 1) * stride + (x + 1)
                sum[idx] = sum[y * stride + (x + 1)] + rowS
                sumSq[idx] = sumSq[y * stride + (x + 1)] + rowSq
            }
        }

        val out = ByteArray(w * h)
        for (y in 0 until h) {
            val y0 = max(0, y - radius)
            val y1 = minOf(h - 1, y + radius)
            for (x in 0 until w) {
                val x0 = max(0, x - radius)
                val x1 = minOf(w - 1, x + radius)
                val area = ((x1 - x0 + 1) * (y1 - y0 + 1)).toDouble()

                val br = (y1 + 1) * stride + (x1 + 1)
                val bl = (y1 + 1) * stride + x0
                val tr = y0 * stride + (x1 + 1)
                val tl = y0 * stride + x0

                val s = (sum[br] + sum[tl] - sum[bl] - sum[tr]).toDouble()
                val sq = (sumSq[br] + sumSq[tl] - sumSq[bl] - sumSq[tr]).toDouble()
                val mean = s / area
                val variance = max(0.0, (sq / area) - mean * mean)
                val thresh = mean * (1.0 + k * ((sqrt(variance) / 128.0) - 1.0))

                val px = gray[y * w + x].toInt() and 0xFF
                out[y * w + x] = if (px < thresh) 0 else 255.toByte()
            }
        }
        return out
    }
}
