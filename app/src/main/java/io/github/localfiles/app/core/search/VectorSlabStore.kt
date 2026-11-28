package io.github.localfiles.app.core.search

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 2-Stage Binary + INT8 Flat Vector Slab (`VSLB`) store.
 * Binary-compatible with `native/rust-core/src/vector_slab.rs`.
 *
 * Stage 1: Scans 1-bit sign vectors (32 B/item for 256-D) via Hamming distance for Top-256 shortlist.
 * Stage 2: Rescores shortlisted slots with exact INT8 dot products (256 B/item for 256-D).
 */
class VectorSlabStore(
    val dir: File,
    val modelId: Int = MODEL_ID_EMBEDDING_GEMMA_2,
    val dim: Int = DEFAULT_DIM
) {
    init {
        require(dim > 0 && dim % 64 == 0) { "Vector dimension must be a multiple of 64" }
    }

    data class ScoredSlot(val slot: Int, val score: Float)

    private val wordsPerVec = dim / 64
    private var count: Int = 0
    private var binWords = LongArray(0)
    private var i8Vecs = ByteArray(0)
    private var liveBits = LongArray(0)

    @Synchronized
    fun size(): Int = count

    @Synchronized
    fun liveCount(): Int {
        var total = 0
        for (w in liveBits) total += java.lang.Long.bitCount(w)
        return total
    }

    @Synchronized
    fun deadRatio(): Float = if (count == 0) 0f else (count - liveCount()).toFloat() / count.toFloat()

    @Synchronized
    fun append(vec: FloatArray): Int {
        require(vec.size == dim) { "Expected $dim-D vector, got ${vec.size}" }
        val (qBin, qI8) = quantizeL2(vec)
        val slot = count

        val newBin = binWords.copyOf((slot + 1) * wordsPerVec)
        System.arraycopy(qBin, 0, newBin, slot * wordsPerVec, wordsPerVec)
        binWords = newBin

        val newI8 = i8Vecs.copyOf((slot + 1) * dim)
        System.arraycopy(qI8, 0, newI8, slot * dim, dim)
        i8Vecs = newI8

        val bmpWord = slot / 64
        if (bmpWord >= liveBits.size) {
            liveBits = liveBits.copyOf(bmpWord + 1)
        }
        liveBits[bmpWord] = liveBits[bmpWord] or (1L shl (slot % 64))
        count = slot + 1
        return slot
    }

    @Synchronized
    fun delete(slot: Int): Boolean {
        if (slot < 0 || slot >= count) return false
        val wordIdx = slot / 64
        val mask = 1L shl (slot % 64)
        val wasLive = (liveBits[wordIdx] and mask) != 0L
        liveBits[wordIdx] = liveBits[wordIdx] and mask.inv()
        return wasLive
    }

    @Synchronized
    fun isLive(slot: Int): Boolean {
        if (slot < 0 || slot >= count) return false
        return (liveBits[slot / 64] and (1L shl (slot % 64))) != 0L
    }

    @Synchronized
    fun search(query: FloatArray, k: Int = 40, shortlist: Int = 256): List<ScoredSlot> {
        if (count == 0 || k <= 0) return emptyList()
        require(query.size == dim) { "Expected $dim-D query, got ${query.size}" }
        val (qBin, qI8) = quantizeL2(query)
        val keep = maxOf(k, shortlist)

        // Stage 1: Hamming distance scan over packed binary slab
        val stage1 = ArrayList<Pair<Int, Int>>(minOf(count, keep * 2))
        for (slot in 0 until count) {
            if (!isLive(slot)) continue
            val base = slot * wordsPerVec
            var hamming = 0
            for (w in 0 until wordsPerVec) {
                hamming += java.lang.Long.bitCount(binWords[base + w] xor qBin[w])
            }
            stage1.add(slot to hamming)
        }
        stage1.sortBy { it.second }
        val candidates = if (stage1.size > keep) stage1.subList(0, keep) else stage1

        // Stage 2: Exact INT8 dot-product rescore
        val scored = candidates.map { (slot, _) ->
            val base = slot * dim
            var dot = 0
            for (i in 0 until dim) {
                dot += i8Vecs[base + i].toInt() * qI8[i].toInt()
            }
            ScoredSlot(slot, dot.toFloat() / (127f * 127f))
        }.sortedByDescending { it.score }

        return if (scored.size > k) scored.subList(0, k) else scored
    }

    @Synchronized
    fun compact(): List<Pair<Int, Int>> {
        val mapping = ArrayList<Pair<Int, Int>>(liveCount())
        var newSlot = 0
        val liveTotal = liveCount()
        val newBin = LongArray(liveTotal * wordsPerVec)
        val newI8 = ByteArray(liveTotal * dim)
        val newBmp = LongArray((liveTotal + 63) / 64)

        for (oldSlot in 0 until count) {
            if (isLive(oldSlot)) {
                System.arraycopy(binWords, oldSlot * wordsPerVec, newBin, newSlot * wordsPerVec, wordsPerVec)
                System.arraycopy(i8Vecs, oldSlot * dim, newI8, newSlot * dim, dim)
                newBmp[newSlot / 64] = newBmp[newSlot / 64] or (1L shl (newSlot % 64))
                mapping.add(oldSlot to newSlot)
                newSlot++
            }
        }
        binWords = newBin
        i8Vecs = newI8
        liveBits = newBmp
        count = newSlot
        return mapping
    }

    @Synchronized
    fun save() {
        dir.mkdirs()
        writeSlabFile(File(dir, "vec_bin.slab"), quant = 1) { bb ->
            for (w in binWords) bb.putLong(w)
        }
        writeSlabFile(File(dir, "vec_i8.slab"), quant = 2) { bb ->
            bb.put(i8Vecs)
        }
        val bmpTmp = File(dir, "live_bitmap.bin.tmp")
        RandomAccessFile(bmpTmp, "rw").use { raf ->
            raf.setLength(0)
            val bb = ByteBuffer.allocate(liveBits.size * 8).order(ByteOrder.LITTLE_ENDIAN)
            for (w in liveBits) bb.putLong(w)
            raf.write(bb.array())
            raf.fd.sync()
        }
        bmpTmp.renameTo(File(dir, "live_bitmap.bin"))
    }

    @Synchronized
    fun load(): Boolean {
        val binFile = File(dir, "vec_bin.slab")
        val i8File = File(dir, "vec_i8.slab")
        val bmpFile = File(dir, "live_bitmap.bin")
        if (!binFile.exists() || !i8File.exists() || !bmpFile.exists()) return false

        val binBytes = binFile.readBytes()
        val i8Bytes = i8File.readBytes()
        val bmpBytes = bmpFile.readBytes()
        if (binBytes.size < HEADER_SIZE || i8Bytes.size < HEADER_SIZE) return false

        val binCount = verifyHeader(binBytes) ?: return false
        val i8Count = verifyHeader(i8Bytes) ?: return false
        if (binCount != i8Count) return false

        val binBb = ByteBuffer.wrap(binBytes, HEADER_SIZE, binBytes.size - HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val loadedBin = LongArray(binCount * wordsPerVec)
        for (i in loadedBin.indices) loadedBin[i] = binBb.getLong()

        val loadedI8 = i8Bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + binCount * dim)
        val bmpBb = ByteBuffer.wrap(bmpBytes).order(ByteOrder.LITTLE_ENDIAN)
        val loadedBmp = LongArray(bmpBytes.size / 8)
        for (i in loadedBmp.indices) loadedBmp[i] = bmpBb.getLong()

        binWords = loadedBin
        i8Vecs = loadedI8
        liveBits = loadedBmp
        count = binCount
        return true
    }

    private fun writeSlabFile(target: File, quant: Byte, writePayload: (ByteBuffer) -> Unit) {
        val payloadBytes = if (quant.toInt() == 1) binWords.size * 8 else i8Vecs.size
        val bb = ByteBuffer.allocate(HEADER_SIZE + payloadBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(VSLB_MAGIC)
        bb.putShort(VSLB_VERSION.toShort())
        bb.putShort(modelId.toShort())
        bb.putShort(dim.toShort())
        bb.put(quant)
        bb.put(0)
        bb.putLong(count.toLong())
        val crc = CRC32().apply { update(bb.array(), 0, 20) }.value.toInt()
        bb.putInt(crc)
        bb.position(HEADER_SIZE)
        writePayload(bb)

        val tmp = File(target.parentFile, "${target.name}.tmp")
        RandomAccessFile(tmp, "rw").use { raf ->
            raf.setLength(0)
            raf.write(bb.array())
            raf.fd.sync()
        }
        tmp.renameTo(target)
    }

    private fun verifyHeader(bytes: ByteArray): Int? {
        for (i in 0 until 4) if (bytes[i] != VSLB_MAGIC[i]) return null
        val bb = ByteBuffer.wrap(bytes, 0, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(4)
        val version = bb.getShort().toInt() and 0xFFFF
        val hdrModel = bb.getShort().toInt() and 0xFFFF
        val hdrDim = bb.getShort().toInt() and 0xFFFF
        bb.get() // quant
        bb.get() // reserved
        val hdrCount = bb.getLong().toInt()
        val storedCrc = bb.getInt()
        val expectedCrc = CRC32().apply { update(bytes, 0, 20) }.value.toInt()
        if (storedCrc != expectedCrc || version != VSLB_VERSION || hdrModel != modelId || hdrDim != dim) {
            return null
        }
        return hdrCount
    }

    companion object {
        const val DEFAULT_DIM = 256
        const val MODEL_ID_EMBEDDING_GEMMA_2 = 2
        const val HEADER_SIZE = 64
        const val VSLB_VERSION = 1
        private val VSLB_MAGIC = byteArrayOf('V'.code.toByte(), 'S'.code.toByte(), 'L'.code.toByte(), 'B'.code.toByte())

        fun quantizeL2(vec: FloatArray): Pair<LongArray, ByteArray> {
            var normSq = 0f
            for (v in vec) normSq += v * v
            val invNorm = if (normSq > 1e-12f) 1f / sqrt(normSq) else 0f

            val words = LongArray(vec.size / 64)
            val q = ByteArray(vec.size)
            for (i in vec.indices) {
                val unit = vec[i] * invNorm
                if (unit >= 0f) {
                    words[i / 64] = words[i / 64] or (1L shl (i % 64))
                }
                val scaled = (unit * 127f).roundToInt().coerceIn(-127, 127)
                q[i] = scaled.toByte()
            }
            return words to q
        }
    }
}
