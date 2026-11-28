package io.github.localfiles.app.core.storage

import java.io.File
import java.io.FileInputStream

/**
 * Modern-JPEG container inspector mirroring `native/rust-core/src/jpeg_inspect.rs`.
 * Automatically flags Ultra HDR gain-map JPEGs and Motion Photo MP4 trailers so
 * `.jxl` Cold Archive never strips HDR brightness curves or embedded live videos.
 */
object JpegContainerInspector {

    enum class JpegSafety {
        SAFE_BASELINE,
        SKIP_ULTRA_HDR,
        SKIP_MOTION_PHOTO,
        INVALID_OR_NOT_JPEG
    }

    private val HDRGM = "hdrgm:".toByteArray(Charsets.US_ASCII)
    private val GAIN_MAP = "GainMap".toByteArray(Charsets.US_ASCII)
    private val MPF = byteArrayOf('M'.code.toByte(), 'P'.code.toByte(), 'F'.code.toByte(), 0)
    private val MOTION_PHOTO = "MotionPhoto".toByteArray(Charsets.US_ASCII)
    private val MICRO_VIDEO = "GCamera:MicroVideo".toByteArray(Charsets.US_ASCII)
    private val FTYP = "ftyp".toByteArray(Charsets.US_ASCII)

    fun inspect(bytes: ByteArray): JpegSafety {
        if (bytes.size < 4 || (bytes[0].toInt() and 0xFF) != 0xFF || (bytes[1].toInt() and 0xFF) != 0xD8) {
            return JpegSafety.INVALID_OR_NOT_JPEG
        }

        if (containsSubslice(bytes, HDRGM) ||
            containsSubslice(bytes, GAIN_MAP) ||
            containsSubslice(bytes, MPF)
        ) {
            return JpegSafety.SKIP_ULTRA_HDR
        }

        if (containsSubslice(bytes, MOTION_PHOTO) ||
            containsSubslice(bytes, MICRO_VIDEO) ||
            hasTrailingMp4AfterEoi(bytes)
        ) {
            return JpegSafety.SKIP_MOTION_PHOTO
        }

        return JpegSafety.SAFE_BASELINE
    }

    fun inspectFile(file: File): JpegSafety {
        if (!file.exists() || !file.isFile || file.length() < 4L) {
            return JpegSafety.INVALID_OR_NOT_JPEG
        }
        // Inspect up to 256 KB header + tail (where XMP/MPF/MotionPhoto trailer reside)
        val len = file.length()
        return if (len <= 512 * 1024L) {
            inspect(file.readBytes())
        } else {
            val head = ByteArray(256 * 1024)
            FileInputStream(file).use { input ->
                val read = input.read(head)
                if (read <= 0) return JpegSafety.INVALID_OR_NOT_JPEG
                val headCheck = inspect(head.copyOf(read))
                if (headCheck != JpegSafety.SAFE_BASELINE) return headCheck
            }
            // Check file tail for trailing MP4 container
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(len - 256 * 1024L)
                val tail = ByteArray(256 * 1024)
                val read = raf.read(tail)
                if (read > 0 && containsSubslice(tail.copyOf(read), FTYP)) {
                    return JpegSafety.SKIP_MOTION_PHOTO
                }
            }
            JpegSafety.SAFE_BASELINE
        }
    }

    private fun hasTrailingMp4AfterEoi(bytes: ByteArray): Boolean {
        val eoiEnd = findEoiEnd(bytes) ?: return false
        if (bytes.size - eoiEnd < 12) return false
        return containsSubslice(bytes, FTYP, startIndex = eoiEnd)
    }

    private fun findEoiEnd(bytes: ByteArray): Int? {
        for (i in 0 until bytes.size - 1) {
            if ((bytes[i].toInt() and 0xFF) == 0xFF && (bytes[i + 1].toInt() and 0xFF) == 0xD9) {
                return i + 2
            }
        }
        return null
    }

    private fun containsSubslice(haystack: ByteArray, needle: ByteArray, startIndex: Int = 0): Boolean {
        if (needle.isEmpty() || haystack.size - startIndex < needle.size) return false
        val limit = haystack.size - needle.size
        for (i in startIndex..limit) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return true
        }
        return false
    }
}
