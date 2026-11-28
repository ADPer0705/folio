package io.github.localfiles.app

import io.github.localfiles.app.core.cleaner.DuplicateDetector
import io.github.localfiles.app.core.model.FileNode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DuplicateDetectorTest {

    private fun fileNode(id: Long, file: File, mtime: Long): FileNode = FileNode(
        id = id,
        contentUri = file.toURI().toString(),
        relPath = "Download/",
        displayName = file.name,
        mimeType = "application/octet-stream",
        sizeBytes = file.length(),
        dateModifiedSec = mtime
    )

    @Test
    fun groupsExactDuplicatesAndRejectsSameSizeDifferentContent() {
        val dir = Files.createTempDirectory("dedupe_test").toFile()
        try {
            val payloadA = ByteArray(24_576) { i -> (i % 251).toByte() }
            val payloadB = payloadA.copyOf().apply { this[12_000] = (this[12_000].toInt() xor 0xFF).toByte() }

            val f1 = File(dir, "doc_copy1.bin").apply { writeBytes(payloadA) }
            val f2 = File(dir, "doc_copy2.bin").apply { writeBytes(payloadA) }
            val f3 = File(dir, "doc_diff_mid.bin").apply { writeBytes(payloadB) } // identical size & head/tail, different middle!

            val groups = runBlocking {
                DuplicateDetector.findDuplicates(
                    listOf(
                        fileNode(1, f1, 100L),
                        fileNode(2, f2, 200L),
                        fileNode(3, f3, 300L)
                    )
                )
            }

            assertEquals(1, groups.size)
            assertEquals(2, groups.first().files.size)
            assertEquals(24_576L, groups.first().recoverableBytes)
        } finally {
            dir.deleteRecursively()
        }
    }
}
