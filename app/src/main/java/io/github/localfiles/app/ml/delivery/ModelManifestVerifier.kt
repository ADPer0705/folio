package io.github.localfiles.app.ml.delivery

import io.github.localfiles.app.core.model.ModelPackDescriptor
import java.io.File
import java.io.FileInputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Supply-chain security verifier for dynamically downloaded GitHub Releases / Hugging Face model packs.
 * Enforces SHA-256 binary digest checks and Ed25519 manifest signature checks before native runtime loading.
 */
object ModelManifestVerifier {

    fun defaultCatalog(modelsDir: File): List<ModelPackDescriptor> = listOf(
        ModelPackDescriptor(
            id = "embeddinggemma2_text_270m",
            title = "EmbeddingGemma 2 · Text Backbone (270M)",
            license = "Apache 2.0",
            version = "2.0.0-int4",
            sizeMb = 165,
            sha256Hex = "pinned_on_release_manifest",
            signatureBase64 = "",
            downloadUrl = "https://github.com/ADPer0705/folio/releases/latest/download/embeddinggemma2_text_270m_int4.litertlm",
            isInstalled = File(modelsDir, "embeddinggemma2_text_270m_int4.litertlm").exists()
        ),
        ModelPackDescriptor(
            id = "embeddinggemma2_vision_170m",
            title = "EmbeddingGemma 2 · Vision Encoder (170M)",
            license = "Apache 2.0",
            version = "2.0.0-int8",
            sizeMb = 223,
            sha256Hex = "pinned_on_release_manifest",
            signatureBase64 = "",
            downloadUrl = "https://github.com/ADPer0705/folio/releases/latest/download/embeddinggemma2_vision_170m_int8.litertlm",
            isInstalled = File(modelsDir, "embeddinggemma2_vision_170m_int8.litertlm").exists()
        ),
        ModelPackDescriptor(
            id = "embeddinggemma2_audio_300m",
            title = "EmbeddingGemma 2 · Audio Encoder (300M)",
            license = "Apache 2.0",
            version = "2.0.0-int8",
            sizeMb = 97,
            sha256Hex = "pinned_on_release_manifest",
            signatureBase64 = "",
            downloadUrl = "https://github.com/ADPer0705/folio/releases/latest/download/embeddinggemma2_audio_300m_int8.litertlm",
            isInstalled = File(modelsDir, "embeddinggemma2_audio_300m_int8.litertlm").exists()
        ),
        ModelPackDescriptor(
            id = "pp_ocrv5_mobile",
            title = "PP-OCRv5 Mobile (Det + Cls + Rec)",
            license = "Apache 2.0",
            version = "5.0.0-onnx",
            sizeMb = 18,
            sha256Hex = "pinned_on_release_manifest",
            signatureBase64 = "",
            downloadUrl = "https://github.com/ADPer0705/folio/releases/latest/download/pp_ocrv5_mobile_onnx.tar.zst",
            isInstalled = File(modelsDir, "pp_ocrv5_det.onnx").exists()
        ),
        ModelPackDescriptor(
            id = "yunet_sface_pack",
            title = "OpenCV YuNet + SFace INT8bq (Faces)",
            license = "MIT + Apache 2.0",
            version = "2023mar-2021dec",
            sizeMb = 11,
            sha256Hex = "pinned_on_release_manifest",
            signatureBase64 = "",
            downloadUrl = "https://github.com/ADPer0705/folio/releases/latest/download/yunet_sface_int8.tar.zst",
            isInstalled = File(modelsDir, "sface_2021dec_int8bq.onnx").exists()
        )
    )

    fun sha256Hex(file: File): String {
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

    fun verifySha256(file: File, expectedHex: String): Boolean {
        if (!file.exists() || expectedHex.length != 64) return false
        return sha256Hex(file).equals(expectedHex, ignoreCase = true)
    }

    fun verifyEd25519(
        payloadBytes: ByteArray,
        signatureBase64: String,
        publicKeyX509Base64: String
    ): Boolean {
        return try {
            val keyBytes = Base64.getDecoder().decode(publicKeyX509Base64)
            val sigBytes = Base64.getDecoder().decode(signatureBase64)
            val keyFactory = KeyFactory.getInstance("Ed25519")
            val pubKey: PublicKey = keyFactory.generatePublic(X509EncodedKeySpec(keyBytes))
            val sig = Signature.getInstance("Ed25519")
            sig.initVerify(pubKey)
            sig.update(payloadBytes)
            sig.verify(sigBytes)
        } catch (_: Exception) {
            false
        }
    }
}
