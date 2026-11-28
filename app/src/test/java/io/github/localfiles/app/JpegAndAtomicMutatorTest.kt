package io.github.localfiles.app

import io.github.localfiles.app.core.storage.AtomicFileMutator
import io.github.localfiles.app.core.storage.JpegContainerInspector
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class JpegAndAtomicMutatorTest {

    @Test
    fun detectsUltraHdrAndMotionPhotosBeforeJxlArchival() {
        val standard = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 0xFF.toByte(), 0xD9.toByte())
        assertEquals(JpegContainerInspector.JpegSafety.SAFE_BASELINE, JpegContainerInspector.inspect(standard))

        val ultraHdr = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte()))
            write("http://ns.adobe.com/hdrgm/1.0/ hdrgm:GainMapMin".toByteArray())
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        assertEquals(JpegContainerInspector.JpegSafety.SKIP_ULTRA_HDR, JpegContainerInspector.inspect(ultraHdr))

        val motionPhoto = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
            write(byteArrayOf(0, 0, 0, 0x18))
            write("ftypmp42isom".toByteArray())
        }.toByteArray()
        assertEquals(JpegContainerInspector.JpegSafety.SKIP_MOTION_PHOTO, JpegContainerInspector.inspect(motionPhoto))
    }

    @Test
    fun atomicSwapPreservesSourceOnVerificationFailureAndRoundTripsLosslessColdRaw() {
        val dir = Files.createTempDirectory("atomic_mutator_test").toFile()
        try {
            val src = File(dir, "sample.log")
            val payload = ("LOCALFILES_DIAGNOSTIC_LOG_LINE_0123456789\n".repeat(200)).toByteArray()
            src.writeBytes(payload)
            val originalMtime = 1_700_000_000_000L
            src.setLastModified(originalMtime)

            val failedTarget = File(dir, "sample.bad")
            val failed = AtomicFileMutator.atomicSwapVerified(
                source = src,
                target = failedTarget,
                writeTemp = { tmp -> tmp.writeBytes("CORRUPT".toByteArray()) },
                verifyRoundTrip = { _, _ -> false }
            )
            assertFalse(failed)
            assertTrue(src.exists())
            assertFalse(failedTarget.exists())

            val result = AtomicFileMutator.compressColdRawLossless(src)
            assertTrue(result.succeeded)
            val gzFile = result.outputFile!!
            assertTrue(gzFile.exists())
            assertFalse(src.exists())
            assertTrue(result.compressedBytes < result.originalBytes)
            assertEquals(originalMtime, gzFile.lastModified())

            val restored = File(dir, "sample_restored.log")
            assertTrue(AtomicFileMutator.restoreColdRawLossless(gzFile, restored))
            assertArrayEquals(payload, restored.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }
}
