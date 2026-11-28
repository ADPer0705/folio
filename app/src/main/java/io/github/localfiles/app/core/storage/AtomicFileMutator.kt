package io.github.localfiles.app.core.storage

import android.content.Context
import android.media.MediaScannerConnection
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Crash-safe Atomic Swap Protocol & Lossless Cold Raw Archiver.
 * Write to `.localfiles.tmp` -> verify round-trip -> preserve mtime -> fsync -> atomic rename -> unlink source.
 */
object AtomicFileMutator {

    data class CompressionResult(
        val succeeded: Boolean,
        val outputFile: File?,
        val originalBytes: Long,
        val compressedBytes: Long
    )

    fun atomicSwapVerified(
        source: File,
        target: File,
        context: Context? = null,
        writeTemp: (File) -> Unit,
        verifyRoundTrip: (File, File) -> Boolean
    ): Boolean {
        if (!source.exists() || !source.isFile) return false
        val parent = target.parentFile ?: return false
        parent.mkdirs()

        val origMtime = source.lastModified()
        val tmp = File(parent, ".${target.name}.localfiles.tmp")
        return try {
            writeTemp(tmp)
            if (!tmp.exists() || tmp.length() <= 0L) {
                tmp.delete()
                return false
            }
            if (!verifyRoundTrip(source, tmp)) {
                tmp.delete()
                return false
            }
            FileOutputStream(tmp, true).use { it.fd.sync() }
            tmp.setLastModified(origMtime)

            if (!tmp.renameTo(target)) {
                tmp.delete()
                return false
            }
            target.setLastModified(origMtime)

            if (target.canonicalPath != source.canonicalPath && source.exists()) {
                source.delete()
            }
            if (context != null) {
                MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null)
            }
            true
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    /**
     * Losslessly compresses cold text/log/JSON/CSV/WAV/BMP files using streaming GZIP
     * with mandatory SHA-256 gunzip round-trip verification before replacing the source.
     */
    fun compressColdRawLossless(source: File, context: Context? = null): CompressionResult {
        if (!source.exists() || !source.isFile) {
            return CompressionResult(false, null, 0L, 0L)
        }
        val origSize = source.length()
        val target = File(source.parentFile, "${source.name}.gz")
        val ok = atomicSwapVerified(
            source = source,
            target = target,
            context = context,
            writeTemp = { tmp ->
                FileInputStream(source).use { input ->
                    FileOutputStream(tmp).use { fos ->
                        GZIPOutputStream(fos).use { gz ->
                            input.copyTo(gz, bufferSize = 64 * 1024)
                        }
                    }
                }
            },
            verifyRoundTrip = { orig, tmp ->
                if (tmp.length() >= orig.length()) return@atomicSwapVerified false
                val origDigest = sha256File(orig)
                val decodedDigest = sha256GzipStream(tmp)
                origDigest == decodedDigest
            }
        )
        return if (ok) {
            CompressionResult(true, target, origSize, target.length())
        } else {
            CompressionResult(false, null, origSize, origSize)
        }
    }

    fun restoreColdRawLossless(compressed: File, target: File, context: Context? = null): Boolean {
        if (!compressed.exists() || !compressed.isFile) return false
        return atomicSwapVerified(
            source = compressed,
            target = target,
            context = context,
            writeTemp = { tmp ->
                GZIPInputStream(FileInputStream(compressed)).use { gz ->
                    FileOutputStream(tmp).use { out ->
                        gz.copyTo(out, bufferSize = 64 * 1024)
                    }
                }
            },
            verifyRoundTrip = { orig, tmp ->
                tmp.length() > 0L && sha256GzipStream(orig) == sha256File(tmp)
            }
        )
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256GzipStream(gzFile: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        GZIPInputStream(FileInputStream(gzFile)).use { gz ->
            while (true) {
                val read = gz.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
