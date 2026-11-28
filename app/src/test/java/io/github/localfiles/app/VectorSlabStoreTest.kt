package io.github.localfiles.app

import io.github.localfiles.app.core.search.VectorSlabStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class VectorSlabStoreTest {

    private fun syntheticVec(seed: Int, dim: Int = 256): FloatArray {
        return FloatArray(dim) { i ->
            sin((seed + 1) * 0.37f + i * 0.19f) + cos(seed * 0.13f - i * 0.07f)
        }
    }

    @Test
    fun twoStageBinaryPlusInt8MatchesExactFp32RecallAndRoundTripsToDisk() {
        val tmpDir = Files.createTempDirectory("vslb_kt_test").toFile()
        try {
            val store = VectorSlabStore(tmpDir)
            val raw = ArrayList<FloatArray>(400)
            for (i in 0 until 400) {
                val v = syntheticVec(i)
                store.append(v)
                raw.add(v)
            }

            val query = syntheticVec(77)
            val hits = store.search(query, k = 10, shortlist = 256)
            assertEquals(77, hits.first().slot)

            // Compare against FP32 brute force
            val qNorm = sqrt(query.sumOf { (it * it).toDouble() }).toFloat()
            val exactTop10 = raw.mapIndexed { idx, v ->
                val vNorm = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
                val dot = v.indices.sumOf { (v[it] * query[it]).toDouble() }.toFloat()
                idx to (dot / (vNorm * qNorm))
            }.sortedByDescending { it.second }.take(10).map { it.first }.toSet()

            val overlap = hits.count { it.slot in exactTop10 }
            assertTrue("Expected Recall@10 >= 9/10, got $overlap", overlap >= 9)

            assertTrue(store.delete(77))
            assertFalse(store.isLive(77))
            assertTrue(store.search(query, k = 5).none { it.slot == 77 })

            val mapping = store.compact()
            assertEquals(399, mapping.size)
            assertEquals(399, store.size())

            store.save()
            val reloaded = VectorSlabStore(tmpDir)
            assertTrue(reloaded.load())
            assertEquals(399, reloaded.size())
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
