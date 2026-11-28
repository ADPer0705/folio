package io.github.localfiles.app.core.search

import android.content.Context
import android.net.Uri
import io.github.localfiles.app.core.database.FileCatalogRepository
import io.github.localfiles.app.core.model.FileNode
import io.github.localfiles.app.core.model.SearchResult
import io.github.localfiles.app.ml.runtime.EmbeddingGemma2Manager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Hybrid Search Engine fusing:
 * 1. Structured Query Filters + SQLite FTS5 BM25
 * 2. 2-Stage Binary + INT8 Vector Slab (queried by EmbeddingGemma 2 Text-270M backbone)
 * via Reciprocal Rank Fusion (RRF, k = 60), with lazy existence verification before UI render.
 */
class HybridSearchEngine(
    private val context: Context,
    private val repository: FileCatalogRepository,
    private val vectorSlab: VectorSlabStore,
    private val embeddingManager: EmbeddingGemma2Manager
) {
    suspend fun search(rawQuery: String, limit: Int = 50): List<SearchResult> = withContext(Dispatchers.IO) {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        val parsed = StructuredQueryParser.parse(trimmed)
        val lexicalHits = repository.searchFtsBm25(parsed, limit = 60)

        val semanticMap = LinkedHashMap<Long, FileNode>()
        val semanticOrderedIds = mutableListOf<Long>()
        if (vectorSlab.size() > 0 && embeddingManager.isTextBackboneAvailable()) {
            val queryVec = embeddingManager.encodeSearchQuery256d(trimmed)
            if (queryVec != null) {
                val slabHits = vectorSlab.search(queryVec, k = 50, shortlist = 256)
                val nodesBySlot = repository.getNodesByVectorSlots(slabHits.map { it.slot })
                for (hit in slabHits) {
                    val node = nodesBySlot[hit.slot] ?: continue
                    semanticMap[node.id] = node
                    semanticOrderedIds += node.id
                }
            }
        }

        val fused = fuseRrf(
            lexicalHits = lexicalHits,
            semanticOrderedIds = semanticOrderedIds,
            semanticNodes = semanticMap,
            limit = limit
        )

        // Lazy verification: confirm file URI still exists before rendering card
        val verified = ArrayList<SearchResult>(fused.size)
        for (item in fused) {
            if (uriExists(item.file.contentUri)) {
                verified += item
            } else {
                repository.deleteMissingByUri(item.file.contentUri)
                item.file.vectorSlot?.let { vectorSlab.delete(it) }
            }
        }
        verified
    }

    private fun uriExists(uriStr: String): Boolean {
        return try {
            val uri = Uri.parse(uriStr)
            if (uri.scheme == "file" && uri.path != null) {
                File(uri.path!!).exists()
            } else {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        fun fuseRrf(
            lexicalHits: List<FileNode>,
            semanticOrderedIds: List<Long>,
            semanticNodes: Map<Long, FileNode>,
            k: Float = 60f,
            limit: Int = 50
        ): List<SearchResult> {
            val scores = HashMap<Long, Float>()
            val nodes = HashMap<Long, FileNode>()
            val sources = HashMap<Long, MutableSet<String>>()

            lexicalHits.forEachIndexed { index, node ->
                val rank = index + 1f
                scores[node.id] = (scores[node.id] ?: 0f) + (1.0f / (k + rank))
                nodes[node.id] = node
                sources.getOrPut(node.id) { linkedSetOf() }.add("FTS5/Meta")
            }

            semanticOrderedIds.forEachIndexed { index, id ->
                val node = semanticNodes[id] ?: return@forEachIndexed
                val rank = index + 1f
                scores[id] = (scores[id] ?: 0f) + (1.0f / (k + rank))
                nodes[id] = node
                sources.getOrPut(id) { linkedSetOf() }.add("EmbeddingGemma2")
            }

            return scores.entries
                .sortedByDescending { it.value }
                .take(limit)
                .mapNotNull { (id, score) ->
                    val node = nodes[id] ?: return@mapNotNull null
                    SearchResult(
                        file = node,
                        rrfScore = score,
                        matchSources = sources[id].orEmpty()
                    )
                }
        }
    }
}
