package io.github.localfiles.app.core.model

enum class FileCategory(val label: String) {
    ALL("All"),
    IMAGES("Photos"),
    VIDEOS("Videos"),
    DOCUMENTS("Documents"),
    AUDIO("Audio"),
    APKS("APKs"),
    ARCHIVES("Archives"),
    LARGE("Large Files")
}

enum class CompressionState(val code: Int, val label: String) {
    RAW(0, "Uncompressed"),
    JXL_COLD(1, "JXL Cold Archive"),
    OXIPNG(2, "OxiPNG Lossless"),
    ZSTD(3, "Zstd Archive"),
    HEVC_ARCHIVAL(4, "HEVC/AV1 Video Saver"),
    SKIPPED_UNSAFE(9, "Skipped (Ultra HDR / Motion Photo)");

    companion object {
        fun fromCode(code: Int): CompressionState =
            entries.firstOrNull { it.code == code } ?: RAW
    }
}

object IndexFlags {
    const val LANE_0_METADATA = 1 shl 0
    const val OCR_EXTRACTED = 1 shl 1
    const val FACE_EMBEDDED = 1 shl 2
    const val VISION_EMBEDDED = 1 shl 3
    const val TEXT_EMBEDDED = 1 shl 4
    const val AUDIO_EMBEDDED = 1 shl 5
}

/**
 * Full EmbeddingGemma 2 (740M, Apache 2.0) selective modality profiles.
 * Active search uses TEXT_270M only; :mlworker runs modalities sequentially and unloads between passes.
 */
enum class EmbeddingGemma2Profile(
    val displayName: String,
    val paramLabel: String,
    val diskSizeMb: Int,
    val activeRamMb: Int,
    val outputDim: Int = 256 // Matryoshka truncated from 768-D -> 256-D
) {
    TEXT_270M(
        displayName = "EmbeddingGemma 2 Text Backbone",
        paramLabel = "270M (INT4/INT8)",
        diskSizeMb = 165,
        activeRamMb = 191
    ),
    TEXT_VISION_440M(
        displayName = "EmbeddingGemma 2 Text + Vision",
        paramLabel = "440M (INT4/INT8)",
        diskSizeMb = 388,
        activeRamMb = 440
    ),
    AUDIO_FULL_740M(
        displayName = "EmbeddingGemma 2 Full Omnimodal (Audio)",
        paramLabel = "740M (INT4/INT8)",
        diskSizeMb = 485,
        activeRamMb = 567
    )
}

enum class ModalityPass(val label: String, val requiredProfile: EmbeddingGemma2Profile?) {
    PASS_A_OCR_DOCS("Pass A: PP-OCRv5 Mobile + PDF/Office", null),
    PASS_B_TEXT_VEC("Pass B: EmbeddingGemma 2 Text-270M", EmbeddingGemma2Profile.TEXT_270M),
    PASS_C_VISION_VEC("Pass C: EmbeddingGemma 2 Vision-440M", EmbeddingGemma2Profile.TEXT_VISION_440M),
    PASS_D_AUDIO_VEC("Pass D: EmbeddingGemma 2 Audio-740M (Lane 2)", EmbeddingGemma2Profile.AUDIO_FULL_740M),
    PASS_E_FACE_CLUSTER("Pass E: YuNet + SFace Clustering", null)
}

enum class WorkerLane {
    LANE_0_INSTANT,
    LANE_1_FAST_PATH_AI,
    LANE_2_COLD_PATH_HEAVY
}

data class FileNode(
    val id: Long = 0L,
    val mediaStoreId: Long? = null,
    val contentUri: String,
    val relPath: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateModifiedSec: Long,
    val dateTakenMs: Long? = null,
    val latE5: Int? = null,
    val lonE5: Int? = null,
    val cityName: String? = null,
    val blake3Hex: String? = null,
    val phash64: Long? = null,
    val blurScore: Float? = null,
    val compressionState: CompressionState = CompressionState.RAW,
    val indexFlags: Int = 0,
    val vectorSlot: Int? = null,
    val isVaulted: Boolean = false
)

data class SearchQuery(
    val rawText: String,
    val ftsTerms: String,
    val categoryFilter: FileCategory? = null,
    val folderHint: String? = null,
    val cityHint: String? = null,
    val yearHint: Int? = null,
    val monthHint: Int? = null, // 1..12
    val fileExtensions: Set<String> = emptySet()
)

data class SearchResult(
    val file: FileNode,
    val rrfScore: Float,
    val matchSources: Set<String>
)

data class StorageSummary(
    val totalIndexedCount: Int = 0,
    val totalIndexedBytes: Long = 0L,
    val imageCount: Int = 0,
    val videoCount: Int = 0,
    val documentCount: Int = 0,
    val audioCount: Int = 0,
    val apkCount: Int = 0,
    val archiveCount: Int = 0,
    val largeFileCount: Int = 0,
    val deepAiPendingCount: Int = 0
)

data class IndexingProgress(
    val lane: WorkerLane = WorkerLane.LANE_0_INSTANT,
    val lane0Done: Boolean = false,
    val pendingAiItems: Int = 0,
    val activePassLabel: String = "Basic search ready",
    val estimatedMinutes: Int = 0,
    val estimatedBatteryPct: Int = 0,
    val isCharging: Boolean = false,
    val thermalStatusLabel: String = "Nominal"
)

data class ModelPackDescriptor(
    val id: String,
    val title: String,
    val license: String,
    val version: String,
    val sizeMb: Int,
    val sha256Hex: String,
    val signatureBase64: String,
    val downloadUrl: String,
    val isInstalled: Boolean = false
)
