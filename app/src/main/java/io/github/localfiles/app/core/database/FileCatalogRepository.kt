package io.github.localfiles.app.core.database

import android.content.ContentValues
import android.database.Cursor
import io.github.localfiles.app.core.model.CompressionState
import io.github.localfiles.app.core.model.FileCategory
import io.github.localfiles.app.core.model.FileNode
import io.github.localfiles.app.core.model.IndexFlags
import io.github.localfiles.app.core.model.SearchQuery
import io.github.localfiles.app.core.model.StorageSummary
import java.util.Calendar
import java.util.Locale

class FileCatalogRepository(private val dbHelper: LocalFilesDbHelper) {

    fun upsertLane0Batch(nodes: List<FileNode>) {
        if (nodes.isEmpty()) return
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            for (node in nodes) {
                val values = ContentValues().apply {
                    if (node.mediaStoreId != null) put("media_store_id", node.mediaStoreId)
                    put("content_uri", node.contentUri)
                    put("rel_path", node.relPath)
                    put("display_name", node.displayName)
                    put("mime_type", node.mimeType)
                    put("size_bytes", node.sizeBytes)
                    put("date_modified_sec", node.dateModifiedSec)
                    if (node.dateTakenMs != null) put("date_taken_ms", node.dateTakenMs)
                    if (node.latE5 != null) put("lat_e5", node.latE5)
                    if (node.lonE5 != null) put("lon_e5", node.lonE5)
                    if (node.cityName != null) put("city_name", node.cityName)
                    put("compression_state", node.compressionState.code)
                    put("index_flags", node.indexFlags or IndexFlags.LANE_0_METADATA)
                    put("is_vaulted", if (node.isVaulted) 1 else 0)
                }

                val existingId = findIdByUri(db, node.contentUri)
                val rowId = if (existingId != null) {
                    db.update("file_nodes", values, "id = ?", arrayOf(existingId.toString()))
                    existingId
                } else {
                    db.insert("file_nodes", null, values)
                }

                if (rowId > 0) {
                    db.execSQL(
                        """
                        INSERT INTO file_fts_store(file_id, display_name, rel_path, city_name)
                        VALUES (?, ?, ?, ?)
                        ON CONFLICT(file_id) DO UPDATE SET
                            display_name = excluded.display_name,
                            rel_path = excluded.rel_path,
                            city_name = COALESCE(NULLIF(excluded.city_name, ''), file_fts_store.city_name)
                        """.trimIndent(),
                        arrayOf<Any>(
                            rowId,
                            node.displayName,
                            node.relPath,
                            node.cityName.orEmpty()
                        )
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getStorageSummary(): StorageSummary {
        val db = dbHelper.readableDatabase
        val cursor = db.rawQuery(
            """
            SELECT
                COUNT(*),
                COALESCE(SUM(size_bytes), 0),
                COALESCE(SUM(CASE WHEN mime_type LIKE 'image/%' THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN mime_type LIKE 'video/%' THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN mime_type LIKE 'application/pdf%' OR mime_type LIKE 'text/%' OR display_name LIKE '%.doc%' OR display_name LIKE '%.xls%' OR display_name LIKE '%.ppt%' THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN mime_type LIKE 'audio/%' THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN display_name LIKE '%.apk' THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN display_name LIKE '%.zip' OR display_name LIKE '%.tar%' OR display_name LIKE '%.7z' OR display_name LIKE '%.zst' THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN size_bytes >= 52428800 THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN (index_flags & ?) = 0 THEN 1 ELSE 0 END), 0)
            FROM file_nodes
            WHERE is_vaulted = 0
            """.trimIndent(),
            arrayOf((IndexFlags.VISION_EMBEDDED or IndexFlags.TEXT_EMBEDDED).toString())
        )
        return cursor.use { c ->
            if (!c.moveToFirst()) StorageSummary()
            else StorageSummary(
                totalIndexedCount = c.getInt(0),
                totalIndexedBytes = c.getLong(1),
                imageCount = c.getInt(2),
                videoCount = c.getInt(3),
                documentCount = c.getInt(4),
                audioCount = c.getInt(5),
                apkCount = c.getInt(6),
                archiveCount = c.getInt(7),
                largeFileCount = c.getInt(8),
                deepAiPendingCount = c.getInt(9)
            )
        }
    }

    fun queryRecentMedia(limit: Int = 200): List<FileNode> {
        val db = dbHelper.readableDatabase
        val sql = """
            SELECT * FROM file_nodes
            WHERE is_vaulted = 0 AND (mime_type LIKE 'image/%' OR mime_type LIKE 'video/%')
            ORDER BY COALESCE(date_taken_ms, date_modified_sec * 1000) DESC
            LIMIT ?
        """.trimIndent()
        return db.rawQuery(sql, arrayOf(limit.toString())).use(::readAllNodes)
    }

    fun queryByCategory(category: FileCategory, limit: Int = 200): List<FileNode> {
        val db = dbHelper.readableDatabase
        val where = when (category) {
            FileCategory.ALL -> "1 = 1"
            FileCategory.IMAGES -> "mime_type LIKE 'image/%'"
            FileCategory.VIDEOS -> "mime_type LIKE 'video/%'"
            FileCategory.DOCUMENTS -> "(mime_type LIKE 'application/pdf%' OR mime_type LIKE 'text/%' OR display_name LIKE '%.doc%' OR display_name LIKE '%.xls%' OR display_name LIKE '%.ppt%')"
            FileCategory.AUDIO -> "mime_type LIKE 'audio/%'"
            FileCategory.APKS -> "display_name LIKE '%.apk'"
            FileCategory.ARCHIVES -> "(display_name LIKE '%.zip' OR display_name LIKE '%.tar%' OR display_name LIKE '%.7z' OR display_name LIKE '%.zst')"
            FileCategory.LARGE -> "size_bytes >= 52428800"
        }
        val order = if (category == FileCategory.LARGE) "size_bytes DESC" else "date_modified_sec DESC"
        val sql = "SELECT * FROM file_nodes WHERE is_vaulted = 0 AND $where ORDER BY $order LIMIT ?"
        return db.rawQuery(sql, arrayOf(limit.toString())).use(::readAllNodes)
    }

    fun searchFtsBm25(query: SearchQuery, limit: Int = 60): List<FileNode> {
        val db = dbHelper.readableDatabase
        val ftsMatch = buildSafeFtsMatch(query.ftsTerms)
        val args = mutableListOf<String>()
        val filters = mutableListOf("fn.is_vaulted = 0")

        if (!query.cityHint.isNullOrBlank()) {
            filters += "LOWER(COALESCE(fn.city_name, '')) = ?"
            args += query.cityHint.lowercase(Locale.ROOT)
        }
        if (!query.folderHint.isNullOrBlank()) {
            filters += "LOWER(fn.rel_path) LIKE ?"
            args += "%${query.folderHint.lowercase(Locale.ROOT)}%"
        }
        if (query.fileExtensions.isNotEmpty()) {
            val extClauses = query.fileExtensions.joinToString(" OR ") { "LOWER(fn.display_name) LIKE ?" }
            filters += "($extClauses)"
            query.fileExtensions.forEach { ext -> args += "%.${ext.lowercase(Locale.ROOT)}" }
        }
        if (query.yearHint != null) {
            val (startMs, endMs) = yearMonthRangeMs(query.yearHint, query.monthHint)
            filters += "COALESCE(fn.date_taken_ms, fn.date_modified_sec * 1000) BETWEEN ? AND ?"
            args += startMs.toString()
            args += endMs.toString()
        }

        val sql = if (ftsMatch.isNotEmpty()) {
            args.add(0, ftsMatch)
            args.add(limit.toString())
            """
            SELECT fn.* FROM file_fts
            JOIN file_nodes fn ON fn.id = file_fts.rowid
            WHERE file_fts MATCH ? AND ${filters.joinToString(" AND ")}
            ORDER BY bm25(file_fts) ASC, fn.date_modified_sec DESC
            LIMIT ?
            """.trimIndent()
        } else {
            args.add(limit.toString())
            """
            SELECT fn.* FROM file_nodes fn
            WHERE ${filters.joinToString(" AND ")}
            ORDER BY COALESCE(fn.date_taken_ms, fn.date_modified_sec * 1000) DESC
            LIMIT ?
            """.trimIndent()
        }
        return db.rawQuery(sql, args.toTypedArray()).use(::readAllNodes)
    }

    fun getNodesByVectorSlots(slots: List<Int>): Map<Int, FileNode> {
        if (slots.isEmpty()) return emptyMap()
        val db = dbHelper.readableDatabase
        val placeholders = slots.joinToString(",") { "?" }
        val args = slots.map { it.toString() }.toTypedArray()
        val list = db.rawQuery(
            "SELECT * FROM file_nodes WHERE is_vaulted = 0 AND vector_slot IN ($placeholders)",
            args
        ).use(::readAllNodes)
        return list.mapNotNull { node -> node.vectorSlot?.let { it to node } }.toMap()
    }

    fun purgeNodeOnVaultMove(contentUri: String): Int? {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        return try {
            var clearedSlot: Int? = null
            db.rawQuery(
                "SELECT id, vector_slot FROM file_nodes WHERE content_uri = ?",
                arrayOf(contentUri)
            ).use { c ->
                if (c.moveToFirst()) {
                    val id = c.getLong(0)
                    if (!c.isNull(1)) clearedSlot = c.getInt(1)
                    db.delete("faces", "file_id = ?", arrayOf(id.toString()))
                    db.delete("file_fts_store", "file_id = ?", arrayOf(id.toString()))
                    db.delete("file_nodes", "id = ?", arrayOf(id.toString()))
                }
            }
            db.setTransactionSuccessful()
            clearedSlot
        } finally {
            db.endTransaction()
        }
    }

    fun deleteMissingByUri(contentUri: String) {
        val db = dbHelper.writableDatabase
        db.delete("file_nodes", "content_uri = ?", arrayOf(contentUri))
    }

    fun updateMediaMetrics(fileId: Long, phash64: Long, blurScore: Float) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("phash64", phash64)
            put("blur_score", blurScore)
        }
        db.update("file_nodes", cv, "id = ?", arrayOf(fileId.toString()))
    }

    fun updateContentHash(fileId: Long, hashHex: String) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("blake3_hex", hashHex)
        }
        db.update("file_nodes", cv, "id = ?", arrayOf(fileId.toString()))
    }

    fun updateCompressionState(fileId: Long, state: CompressionState) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("compression_state", state.code)
        }
        db.update("file_nodes", cv, "id = ?", arrayOf(fileId.toString()))
    }

    fun getCheckpoint(key: String): String? {
        val db = dbHelper.readableDatabase
        return db.rawQuery(
            "SELECT value_text FROM index_checkpoints WHERE key = ?",
            arrayOf(key)
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }

    fun setCheckpoint(key: String, value: String) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("key", key)
            put("value_text", value)
            put("updated_ms", System.currentTimeMillis())
        }
        db.insertWithOnConflict("index_checkpoints", null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun findIdByUri(db: android.database.sqlite.SQLiteDatabase, uri: String): Long? {
        return db.rawQuery("SELECT id FROM file_nodes WHERE content_uri = ?", arrayOf(uri)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else null
        }
    }

    private fun readAllNodes(cursor: Cursor): List<FileNode> {
        val out = ArrayList<FileNode>(cursor.count)
        while (cursor.moveToNext()) {
            out += FileNode(
                id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                mediaStoreId = cursor.getLongOrNull("media_store_id"),
                contentUri = cursor.getString(cursor.getColumnIndexOrThrow("content_uri")),
                relPath = cursor.getString(cursor.getColumnIndexOrThrow("rel_path")),
                displayName = cursor.getString(cursor.getColumnIndexOrThrow("display_name")),
                mimeType = cursor.getString(cursor.getColumnIndexOrThrow("mime_type")),
                sizeBytes = cursor.getLong(cursor.getColumnIndexOrThrow("size_bytes")),
                dateModifiedSec = cursor.getLong(cursor.getColumnIndexOrThrow("date_modified_sec")),
                dateTakenMs = cursor.getLongOrNull("date_taken_ms"),
                latE5 = cursor.getIntOrNull("lat_e5"),
                lonE5 = cursor.getIntOrNull("lon_e5"),
                cityName = cursor.getStringOrNull("city_name"),
                blake3Hex = cursor.getStringOrNull("blake3_hex"),
                phash64 = cursor.getLongOrNull("phash64"),
                blurScore = cursor.getFloatOrNull("blur_score"),
                compressionState = CompressionState.fromCode(cursor.getInt(cursor.getColumnIndexOrThrow("compression_state"))),
                indexFlags = cursor.getInt(cursor.getColumnIndexOrThrow("index_flags")),
                vectorSlot = cursor.getIntOrNull("vector_slot"),
                isVaulted = cursor.getInt(cursor.getColumnIndexOrThrow("is_vaulted")) == 1
            )
        }
        return out
    }

    private fun Cursor.getLongOrNull(col: String): Long? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getLong(idx)
    }

    private fun Cursor.getIntOrNull(col: String): Int? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getInt(idx)
    }

    private fun Cursor.getFloatOrNull(col: String): Float? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getFloat(idx)
    }

    private fun Cursor.getStringOrNull(col: String): String? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getString(idx)
    }

    companion object {
        fun buildSafeFtsMatch(raw: String): String {
            val tokens = raw.trim()
                .split(Regex("\\s+"))
                .map { it.replace(Regex("[^\\p{L}\\p{N}_]"), "") }
                .filter { it.length >= 2 }
            return tokens.joinToString(" ") { "\"$it\"*" }
        }

        private fun yearMonthRangeMs(year: Int, month: Int?): Pair<Long, Long> {
            val start = Calendar.getInstance().apply {
                clear()
                set(Calendar.YEAR, year)
                set(Calendar.MONTH, (month ?: 1) - 1)
                set(Calendar.DAY_OF_MONTH, 1)
            }
            val end = (start.clone() as Calendar).apply {
                if (month != null) add(Calendar.MONTH, 1) else add(Calendar.YEAR, 1)
                add(Calendar.MILLISECOND, -1)
            }
            return start.timeInMillis to end.timeInMillis
        }
    }
}
