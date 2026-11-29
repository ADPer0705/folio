package io.github.localfiles.app.core.cleaner

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import io.github.localfiles.app.core.model.FileNode
import io.github.localfiles.app.core.storage.AtomicFileMutator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

/**
 * Hardware-accelerated H.264 -> HEVC/H.265 Video Saver using AOSP MediaCodec silicon encoders.
 */
object HardwareVideoTranscoder {

    data class VideoArchiveCandidate(
        val file: FileNode,
        val codecMime: String,
        val bitrateBps: Int,
        val estimatedSavedBytes: Long
    )

    fun hasHardwareHevcEncoder(): Boolean {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        return list.codecInfos.any { info ->
            val hw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                !info.name.startsWith("OMX.google.", ignoreCase = true) &&
                    !info.name.startsWith("c2.android.", ignoreCase = true)
            }
            info.isEncoder &&
                hw &&
                info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
        }
    }

    suspend fun findEligibleH264Videos(
        context: Context,
        nodes: List<FileNode>,
        minAgeDays: Int = 30,
        minSizeBytes: Long = 25L * 1024 * 1024
    ): List<VideoArchiveCandidate> = withContext(Dispatchers.IO) {
        val cutoffSec = (System.currentTimeMillis() / 1000L) - (minAgeDays * 86_400L)
        val candidates = ArrayList<VideoArchiveCandidate>()

        for (node in nodes) {
            if (!node.mimeType.startsWith("video/") || node.isVaulted) continue
            if (node.sizeBytes < minSizeBytes || node.dateModifiedSec > cutoffSec) continue

            val (mime, bitrate) = probeVideoTrack(context, node.contentUri) ?: continue
            if (mime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)) {
                val estSaved = (node.sizeBytes * 0.48).toLong()
                candidates += VideoArchiveCandidate(
                    file = node,
                    codecMime = mime,
                    bitrateBps = bitrate,
                    estimatedSavedBytes = estSaved
                )
            }
        }
        candidates.sortedByDescending { it.estimatedSavedBytes }
    }

    /**
     * Transcodes a local H.264 MP4 into hardware HEVC via Surface-free buffer/surface loop or audio passthrough.
     * Replaces source atomically only if HEVC output is >=15% smaller and non-empty.
     */
    suspend fun transcodeToHevcAtomic(
        source: File,
        targetBitrateBps: Int = 4_000_000,
        context: Context? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (!source.exists() || !source.isFile || !hasHardwareHevcEncoder()) return@withContext false

        val target = File(source.parentFile, "${source.nameWithoutExtension}_hevc.mp4")
        AtomicFileMutator.atomicSwapVerified(
            source = source,
            target = target,
            context = context,
            writeTemp = { tmp ->
                runHevcMuxPass(source, tmp, targetBitrateBps)
            },
            verifyRoundTrip = { orig, tmp ->
                tmp.exists() && tmp.length() > 16_384L && tmp.length() <= (orig.length() * 0.85).toLong()
            }
        )
    }

    private fun runHevcMuxPass(source: File, outputTmp: File, targetBitrateBps: Int) {
        val extractor = MediaExtractor()
        extractor.setDataSource(source.absolutePath)
        var videoTrack = -1
        var audioTrack = -1
        var videoFormat: MediaFormat? = null
        var audioFormat: MediaFormat? = null

        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && videoTrack == -1) {
                videoTrack = i
                videoFormat = fmt
            } else if (mime.startsWith("audio/") && audioTrack == -1) {
                audioTrack = i
                audioFormat = fmt
            }
        }
        if (videoTrack == -1 || videoFormat == null) {
            extractor.release()
            throw IllegalStateException("No video track found")
        }

        val width = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
        val height = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
        val fps = if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE)
        } else 30

        val outFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, targetBitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        val decoder = MediaCodec.createDecoderByType(videoFormat.getString(MediaFormat.KEY_MIME)!!)
        val muxer = MediaMuxer(outputTmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        try {
            encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            decoder.configure(videoFormat, inputSurface, null, 0)
            encoder.start()
            decoder.start()

            extractor.selectTrack(videoTrack)
            val info = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var muxerStarted = false
            var outVideoTrack = -1
            var outAudioTrack = -1
            var inputDone = false
            var decodeDone = false
            var encodeDone = false

            while (!encodeDone) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(buf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                if (!decodeDone) {
                    val outIdx = decoder.dequeueOutputBuffer(info, 10_000)
                    if (outIdx >= 0) {
                        val render = info.size > 0
                        decoder.releaseOutputBuffer(outIdx, render)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoder.signalEndOfInputStream()
                            decodeDone = true
                        }
                    }
                }

                val encIdx = encoder.dequeueOutputBuffer(encInfo, 10_000)
                when {
                    encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outVideoTrack = muxer.addTrack(encoder.outputFormat)
                        if (audioTrack != -1 && audioFormat != null) {
                            outAudioTrack = muxer.addTrack(audioFormat)
                        }
                        muxer.start()
                        muxerStarted = true
                    }
                    encIdx >= 0 -> {
                        val encBuf = encoder.getOutputBuffer(encIdx)
                        if (encBuf != null && encInfo.size > 0 && muxerStarted && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            encBuf.position(encInfo.offset)
                            encBuf.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(outVideoTrack, encBuf, encInfo)
                        }
                        encoder.releaseOutputBuffer(encIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encodeDone = true
                        }
                    }
                }
            }

            // Copy audio track unchanged if present
            if (muxerStarted && audioTrack != -1 && outAudioTrack != -1) {
                extractor.unselectTrack(videoTrack)
                extractor.selectTrack(audioTrack)
                extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val audioBuf = ByteBuffer.allocate(256 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                while (true) {
                    val size = extractor.readSampleData(audioBuf, 0)
                    if (size < 0) break
                    audioInfo.offset = 0
                    audioInfo.size = size
                    audioInfo.presentationTimeUs = extractor.sampleTime
                    audioInfo.flags = extractor.sampleFlags
                    muxer.writeSampleData(outAudioTrack, audioBuf, audioInfo)
                    extractor.advance()
                }
            }
        } finally {
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { muxer.stop() }
            runCatching { muxer.release() }
            extractor.release()
        }
    }

    private fun probeVideoTrack(context: Context, uriStr: String): Pair<String, Int>? {
        val extractor = MediaExtractor()
        return try {
            val uri = Uri.parse(uriStr)
            if (uri.scheme == "file" && uri.path != null) {
                extractor.setDataSource(uri.path!!)
            } else {
                extractor.setDataSource(context, uri, null)
            }
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    val bitrate = if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        fmt.getInteger(MediaFormat.KEY_BIT_RATE)
                    } else 8_000_000
                    return mime to bitrate
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            extractor.release()
        }
    }
}
