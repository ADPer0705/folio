package io.github.localfiles.app

import io.github.localfiles.app.core.model.EmbeddingGemma2Profile
import io.github.localfiles.app.ml.runtime.EmbeddingGemma2Manager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class EmbeddingGemma2LifecycleTest {

    @Test
    fun enforcesSingleActiveModalityAndUnloadsOnTrim() {
        val dir = Files.createTempDirectory("gemma_lifecycle_test").toFile()
        try {
            val manager = EmbeddingGemma2Manager(dir) { text ->
                FloatArray(256) { i -> (text.length + i).toFloat() }
            }
            assertNull(manager.activeProfile)

            val qVec = manager.encodeSearchQuery256d("sunset at beach")
            assertNotNull(qVec)
            assertEquals(EmbeddingGemma2Profile.TEXT_270M, manager.activeProfile)

            // Switching to Vision unloads Text-only and keeps only one active profile
            manager.activateProfile(EmbeddingGemma2Profile.TEXT_VISION_440M)
            assertEquals(EmbeddingGemma2Profile.TEXT_VISION_440M, manager.activeProfile)

            manager.activateProfile(EmbeddingGemma2Profile.AUDIO_FULL_740M)
            assertEquals(EmbeddingGemma2Profile.AUDIO_FULL_740M, manager.activeProfile)

            manager.onTrimMemory(15)
            assertNull(manager.activeProfile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
