package io.github.localfiles.app

import io.github.localfiles.app.core.model.FileNode
import io.github.localfiles.app.core.search.HybridSearchEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridSearchRrfTest {

    private fun node(id: Long, name: String) = FileNode(
        id = id,
        contentUri = "content://media/external/file/$id",
        relPath = "DCIM/",
        displayName = name,
        mimeType = "image/jpeg",
        sizeBytes = 1024L,
        dateModifiedSec = 1_700_000_000L
    )

    @Test
    fun rrfFusesLexicalAndSemanticHitsCorrectly() {
        val n1 = node(1, "receipt_cafe.jpg")
        val n2 = node(2, "beach_sunset.jpg")
        val n3 = node(3, "invoice_4092.pdf")

        val fused = HybridSearchEngine.fuseRrf(
            lexicalHits = listOf(n3, n1),
            semanticOrderedIds = listOf(2L, 1L),
            semanticNodes = mapOf(1L to n1, 2L to n2)
        )

        // n1 appears in both lists so it gets the highest combined RRF score
        assertEquals(1L, fused.first().file.id)
        assertTrue(fused.first().matchSources.containsAll(setOf("FTS5/Meta", "EmbeddingGemma2")))
        assertEquals(3, fused.size)
    }
}
