package io.github.localfiles.app.core.security

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.localfiles.app.core.database.FileCatalogRepository
import io.github.localfiles.app.core.search.VectorSlabStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed AES-256-GCM Encrypted Vault.
 * - Uses StrongBox when available, TEE fallback otherwise.
 * - Streams large files in 64 KB AES-GCM chunks so 2 GB videos encrypt in <2 MB RAM.
 * - Atomically purges all main-index metadata, FTS5 tokens, faces, and vector bits on vaulting.
 */
class VaultCryptoManager(
    private val context: Context,
    private val repository: FileCatalogRepository,
    private val vectorSlab: VectorSlabStore
) {
    data class VaultItem(val id: String, val displayName: String, val sizeBytes: Long, val createdMs: Long)

    private val vaultDir: File = File(context.filesDir, "vault").apply { mkdirs() }
    private val random = SecureRandom()

    fun listVaultItems(): List<VaultItem> {
        return vaultDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".lfv") }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                VaultItem(
                    id = f.nameWithoutExtension,
                    displayName = f.nameWithoutExtension.substringAfter('_', f.nameWithoutExtension),
                    sizeBytes = f.length(),
                    createdMs = f.lastModified()
                )
            } ?: emptyList()
    }

    suspend fun moveFileToVault(sourceFile: File, originalContentUri: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            if (!sourceFile.exists() || !sourceFile.isFile) return@withContext false

            val safeName = sourceFile.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val destFile = File(vaultDir, "${System.currentTimeMillis()}_$safeName.lfv")
            val tmpFile = File(vaultDir, ".${destFile.name}.tmp")

            val dekBytes = ByteArray(32).also { random.nextBytes(it) }
            val dek = SecretKeySpec(dekBytes, "AES")
            val (wrappedDek, wrapIv) = wrapDekWithKeystore(dekBytes)

            try {
                FileInputStream(sourceFile).use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        // Header: magic("LFV1") | wrapIvLen(1B) | wrapIv | wrappedLen(2B) | wrappedDek
                        output.write(byteArrayOf('L'.code.toByte(), 'F'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte()))
                        output.write(wrapIv.size)
                        output.write(wrapIv)
                        output.write((wrappedDek.size ushr 8) and 0xFF)
                        output.write(wrappedDek.size and 0xFF)
                        output.write(wrappedDek)

                        val buffer = ByteArray(CHUNK_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            val chunkIv = ByteArray(12).also { random.nextBytes(it) }
                            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                                init(Cipher.ENCRYPT_MODE, dek, GCMParameterSpec(128, chunkIv))
                            }
                            val encrypted = cipher.doFinal(buffer, 0, read)
                            output.write(chunkIv)
                            output.write((encrypted.size ushr 24) and 0xFF)
                            output.write((encrypted.size ushr 16) and 0xFF)
                            output.write((encrypted.size ushr 8) and 0xFF)
                            output.write(encrypted.size and 0xFF)
                            output.write(encrypted)
                        }
                        output.fd.sync()
                    }
                }
                if (!tmpFile.renameTo(destFile)) {
                    tmpFile.delete()
                    return@withContext false
                }

                // Zero cross-contamination purge from main index before/on unlinking
                val uriToPurge = originalContentUri ?: Uri.fromFile(sourceFile).toString()
                val clearedSlot = repository.purgeNodeOnVaultMove(uriToPurge)
                if (clearedSlot != null) {
                    vectorSlab.delete(clearedSlot)
                }
                sourceFile.delete()
                true
            } catch (_: Exception) {
                tmpFile.delete()
                false
            } finally {
                dekBytes.fill(0)
            }
        }

    fun isStrongBoxSupported(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
    }

    private fun getOrCreateMasterKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val specBuilder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)

        if (isStrongBoxSupported() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            specBuilder.setIsStrongBoxBacked(true)
        }

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        return try {
            kg.init(specBuilder.build())
            kg.generateKey()
        } catch (_: Exception) {
            // Fallback to TEE if StrongBox rejects key creation
            val teeSpec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            kg.init(teeSpec)
            kg.generateKey()
        }
    }

    private fun wrapDekWithKeystore(dekBytes: ByteArray): Pair<ByteArray, ByteArray> {
        val master = getOrCreateMasterKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, master)
        return cipher.doFinal(dekBytes) to cipher.iv
    }

    private fun unwrapDekWithKeystore(wrappedDek: ByteArray, wrapIv: ByteArray): ByteArray {
        val master = getOrCreateMasterKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, master, GCMParameterSpec(128, wrapIv))
        return cipher.doFinal(wrappedDek)
    }

    suspend fun restoreFromVault(vaultItemId: String, destinationDir: File): File? =
        withContext(Dispatchers.IO) {
            val sourceEnc = File(vaultDir, "$vaultItemId.lfv")
            if (!sourceEnc.exists() || !sourceEnc.isFile) return@withContext null
            destinationDir.mkdirs()

            val originalName = vaultItemId.substringAfter('_', vaultItemId)
            val targetFile = File(destinationDir, originalName)
            val tmpFile = File(destinationDir, ".${originalName}.restore.tmp")
            var dekBytes = ByteArray(0)

            try {
                FileInputStream(sourceEnc).use { input ->
                    val magic = ByteArray(4)
                    if (input.read(magic) != 4 || String(magic, Charsets.US_ASCII) != "LFV1") {
                        return@withContext null
                    }
                    val wrapIvLen = input.read()
                    if (wrapIvLen <= 0 || wrapIvLen > 64) return@withContext null
                    val wrapIv = ByteArray(wrapIvLen)
                    if (input.read(wrapIv) != wrapIvLen) return@withContext null

                    val b1 = input.read()
                    val b2 = input.read()
                    val wrappedLen = (b1 shl 8) or b2
                    if (wrappedLen <= 0 || wrappedLen > 1024) return@withContext null
                    val wrappedDek = ByteArray(wrappedLen)
                    if (input.read(wrappedDek) != wrappedLen) return@withContext null

                    dekBytes = unwrapDekWithKeystore(wrappedDek, wrapIv)
                    val dek = SecretKeySpec(dekBytes, "AES")

                    FileOutputStream(tmpFile).use { output ->
                        val chunkIv = ByteArray(12)
                        val lenBuf = ByteArray(4)
                        while (true) {
                            val ivRead = input.read(chunkIv)
                            if (ivRead <= 0) break
                            if (ivRead != 12 || input.read(lenBuf) != 4) {
                                throw IllegalStateException("Truncated vault chunk header")
                            }
                            val encLen = ((lenBuf[0].toInt() and 0xFF) shl 24) or
                                ((lenBuf[1].toInt() and 0xFF) shl 16) or
                                ((lenBuf[2].toInt() and 0xFF) shl 8) or
                                (lenBuf[3].toInt() and 0xFF)
                            val encBytes = ByteArray(encLen)
                            var offset = 0
                            while (offset < encLen) {
                                val r = input.read(encBytes, offset, encLen - offset)
                                if (r <= 0) throw IllegalStateException("Truncated vault chunk payload")
                                offset += r
                            }
                            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                                init(Cipher.DECRYPT_MODE, dek, GCMParameterSpec(128, chunkIv))
                            }
                            output.write(cipher.doFinal(encBytes))
                        }
                        output.fd.sync()
                    }
                }
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.delete()
                    return@withContext null
                }
                sourceEnc.delete()
                targetFile
            } catch (_: Exception) {
                tmpFile.delete()
                null
            } finally {
                dekBytes.fill(0)
            }
        }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "localfiles_vault_master_v1"
        private const val CHUNK_SIZE = 64 * 1024
    }
}
