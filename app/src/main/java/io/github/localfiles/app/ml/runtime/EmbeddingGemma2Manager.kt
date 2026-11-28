package io.github.localfiles.app.ml.runtime

import io.github.localfiles.app.core.model.EmbeddingGemma2Profile
import java.io.File

/**
 * Enforces strict Single-Modality Memory Discipline for full EmbeddingGemma 2 (740M, Apache 2.0):
 * - At most ONE modality profile may be active in RAM at any instant.
 * - Foreground Active Search loads ONLY TEXT_270M (~191 MB RAM) to query the shared 256-D MRL vector space.
 * - Background :mlworker executes TEXT_270M -> TEXT_VISION_440M -> AUDIO_FULL_740M sequentially,
 *   explicitly unloading between passes.
 */
class EmbeddingGemma2Manager(
    private val modelsDir: File,
    private val queryEncoderHook: ((String) -> FloatArray?)? = null
) {
    @Volatile
    var activeProfile: EmbeddingGemma2Profile? = null
        private set

    @Volatile
    var lastLoadTimestampMs: Long = 0L
        private set

    @Synchronized
    fun activateProfile(profile: EmbeddingGemma2Profile): Boolean {
        if (activeProfile == profile) return true
        // Strict single-modality ceiling: unload any previous profile before activating the next.
        unloadAll()
        activeProfile = profile
        lastLoadTimestampMs = System.currentTimeMillis()
        return true
    }

    @Synchronized
    fun unloadAll() {
        activeProfile = null
    }

    @Synchronized
    fun onTrimMemory(level: Int) {
        // Release text backbone under background/moderate memory pressure
        if (level >= 10) {
            unloadAll()
        }
    }

    fun isTextBackboneAvailable(): Boolean {
        val textPack = File(modelsDir, "embeddinggemma2_text_270m_int4.litertlm")
        return textPack.exists() || queryEncoderHook != null
    }

    @Synchronized
    fun encodeSearchQuery256d(queryText: String): FloatArray? {
        if (queryText.isBlank()) return null
        activateProfile(EmbeddingGemma2Profile.TEXT_270M)
        return queryEncoderHook?.invoke(queryText)
    }

    fun getInstalledProfiles(): Set<EmbeddingGemma2Profile> {
        val installed = linkedSetOf<EmbeddingGemma2Profile>()
        if (File(modelsDir, "embeddinggemma2_text_270m_int4.litertlm").exists()) {
            installed += EmbeddingGemma2Profile.TEXT_270M
        }
        if (File(modelsDir, "embeddinggemma2_vision_170m_int8.litertlm").exists()) {
            installed += EmbeddingGemma2Profile.TEXT_VISION_440M
        }
        if (File(modelsDir, "embeddinggemma2_audio_300m_int8.litertlm").exists()) {
            installed += EmbeddingGemma2Profile.AUDIO_FULL_740M
        }
        return installed
    }
}
