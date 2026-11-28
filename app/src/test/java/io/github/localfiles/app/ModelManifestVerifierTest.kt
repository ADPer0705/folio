package io.github.localfiles.app

import io.github.localfiles.app.ml.delivery.ModelManifestVerifier
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class ModelManifestVerifierTest {

    @Test
    fun verifiesValidSha256AndEd25519SignatureAndRejectsTampering() {
        val tmpFile = Files.createTempFile("model_pack_test", ".litertlm").toFile()
        try {
            val payload = "EMBEDDING_GEMMA_2_TEST_WEIGHTS".toByteArray()
            tmpFile.writeBytes(payload)

            val digest = ModelManifestVerifier.sha256Hex(tmpFile)
            assertTrue(ModelManifestVerifier.verifySha256(tmpFile, digest))
            assertFalse(ModelManifestVerifier.verifySha256(tmpFile, "0".repeat(64)))

            val kpg = KeyPairGenerator.getInstance("Ed25519")
            val kp = kpg.generateKeyPair()
            val signer = Signature.getInstance("Ed25519").apply {
                initSign(kp.private)
                update(payload)
            }
            val sigB64 = Base64.getEncoder().encodeToString(signer.sign())
            val pubB64 = Base64.getEncoder().encodeToString(kp.public.encoded)

            assertTrue(ModelManifestVerifier.verifyEd25519(payload, sigB64, pubB64))
            assertFalse(
                ModelManifestVerifier.verifyEd25519(
                    "TAMPERED_WEIGHTS".toByteArray(),
                    sigB64,
                    pubB64
                )
            )
        } finally {
            tmpFile.delete()
        }
    }
}
