package io.github.localfiles.app.core.cleaner

import android.content.Context
import android.net.Uri
import io.github.localfiles.app.core.database.FileCatalogRepository
import io.github.localfiles.app.core.model.FileNode
import io.github.localfiles.app.core.search.VectorSlabStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * High-ROI 3-stage exact duplicate detector:
 * 1. Size-bucketing (`sizeBytes > 0`, >1 file with same byte size)
 * 2. Partial 16 KB head+tail fingerprint to reject false collisions with minimal flash I/O
 * 3. Full streaming SHA-256 verification (64 KB buffer)
 */
object DuplicateDetector {

    data class DuplicateGroup(
        val hashHex: String,
        val sizeBytes: Long,
        val files: List<FileNode>,
        val recoverableBytes: Long
    )

    suspend fun findDuplicates(
        nodes: List<FileNode>,
        context: Context? = null
    ): List<DuplicateGroup> = withContext(Dispatchers.IO) {
        val sizeBuckets = nodes
            .filter { it.sizeBytes > 0L && !it.isVaulted }
            .groupBy { it.sizeBytes }
            .filterValues { it.size > 1 }

        if (sizeBuckets.isEmpty()) return@withContext emptyList()

        val groups = ArrayList<DuplicateGroup>()
        for ((sizeBytes, candidates) in sizeBuckets) {
            val partialBuckets = candidates.groupBy { node ->
                computePartialFingerprint(node, context)
            }.filterKeys { it != null }.filterValues { it.size > 1 }

            for (partialGroup in partialBuckets.values) {
                val fullBuckets = partialGroup.groupBy { node ->
                    computeFullSha256(node, context)
                }.filterKeys { it != null }.filterValues { it.size > 1 }

                for ((fullHash, exactFiles) in fullBuckets) {
                    val ordered = exactFiles.sortedBy { it.dateModifiedSec }
                    groups += DuplicateGroup(
                        hashHex = fullHash!!,
                        sizeBytes = sizeBytes,
                        files = ordered,
                        recoverableBytes = sizeBytes * (ordered.size - 1)
                    )
                }
            }
        }
        groups.sortedByDescending { it.recoverableBytes }
    }

    fun persistHashes(repository: FileCatalogRepository, groups: List<DuplicateGroup>) {
        for (group in groups) {
            for (node in group.files) {
                if (node.id > 0L) {
                    repository.updateContentHash(node.id, group.hashHex)
                }
            }
        }
    }

    suspend fun deleteDuplicates(
        filesToDelete: List<FileNode>,
        repository: FileCatalogRepository,
        vectorSlab: VectorSlabStore,
        context: Context? = null
    ): Int = withContext(Dispatchers.IO) {
        var deleted = 0
        for (node in filesToDelete) {
            val localFile = resolveLocalFile(node.contentUri)
            val removed = if (localFile != null) {
                localFile.delete()
            } else if (node.contentUri.startsWith("content://") && context != null) {
                context.contentResolver.delete(Uri.parse(node.contentUri), null, null) > 0
            } else {
                false
            }
            if (removed) {
                node.vectorSlot?.let { vectorSlab.delete(it) }
                repository.deleteMissingByUri(node.contentUri)
                deleted++
            }
        }
        deleted
    }

    private fun computePartialFingerprint(node: FileNode, context: Context?): String? {
        return try {
            val localFile = resolveLocalFile(node.contentUri)
            if (localFile != null) {
                if (!localFile.exists() || !localFile.isFile) return null
                val md = MessageDigest.getInstance("SHA-256")
                RandomAccessFile(localFile, "r").use { raf ->
                    val len = raf.length()
                    val buf = ByteArray(8192)
                    val headRead = raf.read(buf, 0, minOf(buf.size.toLong(), len).toInt())
                    if (headRead > 0) md.update(buf, 0, headRead)
                    if (len > 8192L) {
                        val tailStart = maxOf(8192L, len - 8192L)
                        raf.seek(tailStart)
                        val tailRead = raf.read(buf)
                        if (tailRead > 0) md.update(buf, 0, tailRead)
                    }
                }
                return md.digest().toHex()
            }

            // ContentResolver fallback: read first 16 KB
            openNodeStream(node, context)?.use { input ->
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(16 * 1024)
                val read = input.read(buf)
                if (read > 0) md.update(buf, 0, read)
                md.digest().toHex()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun computeFullSha256(node: FileNode, context: Context?): String? {
        return try {
            openNodeStream(node, context)?.use { input ->
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
                md.digest().toHex()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun openNodeStream(node: FileNode, context: Context?): InputStream? {
        return try {
            val localFile = resolveLocalFile(node.contentUri)
            when {
                localFile != null -> FileInputStream(localFile)
                node.contentUri.startsWith("content://") && context != null ->
                    context.contentResolver.openInputStream(Uri.parse(node.contentUri))
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveLocalFile(uriString: String): File? {
        return try {
            if (uriString.startsWith("file:")) {
                File(java.net.URI.create(uriString))
            } else if (uriString.startsWith("/")) {
                File(uriString)
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
