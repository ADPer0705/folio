# LocalFiles — Local-First Smart Files & Media App for Android
## Technical Design Specification (Tier-2+ Full EmbeddingGemma 2 · GitHub Releases Edition)

## 1. Executive Summary & Locked Architecture

- **App Identity:** `LocalFiles` (`io.github.localfiles.app`), licensed under **Apache 2.0**.
- **Distribution Channel:** **GitHub Releases only** (`arm64-v8a` signed APK + `SHA256SUMS.txt`). Zero Google Play upload, zero Google Play Services (`com.google.android.gms` strictly forbidden), Obtainium-ready.
- **Single Target Hardware Floor (Tier 2+ Only):**
  - **Android 10 (API 29+)**, **`arm64-v8a` only**, **6 GB+ RAM**.
- **Unified AI Core — Full Modular EmbeddingGemma 2 (740M, Apache 2.0):**
  - Maps text, code, OCR text, photos, video keyframes, and audio/voice notes into **one unified 768-D vector space** (Matryoshka-truncated to **256-D** INT8 + 1-bit sign).
  - **Selective Modality Loading (Strict Single-Modality Memory Discipline):**
    - **Active Search (`:main` foreground):** Loads **ONLY the 270M Text Backbone** (~165 MB disk, ~191 MB active RAM) to query the entire shared 256-D index across all media types.
    - **Background Indexing (`:mlworker` isolated process):** Never holds two heavy encoders in RAM simultaneously. Executes sequential passes, unloading and reclaiming memory between passes:
      - **Pass A:** `PP-OCRv5 Mobile` (Apache 2.0) + `PdfBox-Android` + streaming Office XML → SQLite FTS5
      - **Pass B:** EmbeddingGemma 2 **Text-Only (270M)** (~191 MB RAM) → embeds documents, code, OCR text
      - **Pass C:** EmbeddingGemma 2 **Text+Vision (440M)** (~380–440 MB RAM) → embeds photos & sampled video keyframes
      - **Pass D:** EmbeddingGemma 2 **Audio / Full (570M/740M)** (~450–567 MB RAM, Lane 2 charging-only) → embeds voice notes & audio
      - **Pass E:** `OpenCV YuNet` (MIT, 0.25 MB) + `OpenCV SFace INT8bq` (Apache 2.0, 10.7 MB) → Quality-Gated Two-Tier Face Clustering

## 2. Atomic ML Stack & 2-Stage `mmap` Vector Slab (`VSLB`)
- **Zero-GMS Stack:** EmbeddingGemma 2 (Apache 2.0), PP-OCRv5 Mobile (Apache 2.0), PdfBox-Android (Apache 2.0), OpenCV YuNet (MIT), OpenCV SFace (Apache 2.0), LaMa-Dilated optional (Apache 2.0).
- **2-Stage Binary + INT8 `mmap` Vector Slab:**
  - `vec_bin.slab`: 1-bit sign vectors (`256-D` = 32 bytes/item → 1.6 MB for 50k items).
  - `vec_i8.slab`: L2-normalized INT8 vectors (`256-D` = 256 bytes/item → 12.8 MB for 50k items).
  - `live_bitmap.bin`: O(1) deletion bitmask; Lane 2 compaction at >15% dead ratio.
  - Stage 1 XOR+popcount shortlist Top-256 → Stage 2 exact INT8 dot-product rescore → fused with SQLite FTS5 `BM25` + Structured Filters via Reciprocal Rank Fusion ($k=60$).

## 3. Storage Reclamation, Safety & 3-Lane Scheduler
- **Primary Heroes:** BLAKE3 exact deduplication, `dHash64` + Laplacian blur burst cleanup, opt-in hardware `MediaCodec` HEVC/AV1 video archival.
- **Bit-Exact Lossless:** `OxiPNG`, `Zstd`, and opt-in `libjxl` Cold Archive (>30d baseline JPEGs, auto-skipping Ultra HDR & Motion Photos, SHA-256 round-trip verified, `JxlShareProxyProvider` for external sharing).
- **3-Lane Scheduler:** Lane 0 Instant metadata/EXIF/offline GeoNames (`<2s`); Lane 1 Fast-Path AI (`:mlworker`, capped 20 items/hr on battery, spills overflow to Lane 2); Lane 2 Cold-Path Heavy (charging + idle + batteryNotLow, yields at `THERMAL_STATUS_MODERATE`).

## 4. Privacy, Vault & 16 KB Alignment
- `android:allowBackup="false"`, explicit `data_extraction_rules.xml` exclusion.
- StrongBox/TEE Android Keystore + streaming AES-256-GCM Vault + `FLAG_SECURE` + atomic purge from main index.
- Ed25519 + SHA-256 model manifest verification.
- All `.so` targets built with `-Wl,-z,max-page-size=16384` and verified via `scripts/verify_16kb_elf.sh`.
