package io.github.localfiles.app.core.search

import io.github.localfiles.app.core.model.FileCategory
import io.github.localfiles.app.core.model.SearchQuery
import io.github.localfiles.app.core.storage.OfflineCityLookup
import java.util.Locale

/**
 * Parses natural-language queries into structured filters (file extensions, folders,
 * month/year, offline GeoNames cities) plus remaining FTS5/semantic terms.
 */
object StructuredQueryParser {

    private val monthMap = mapOf(
        "jan" to 1, "january" to 1,
        "feb" to 2, "february" to 2,
        "mar" to 3, "march" to 3,
        "apr" to 4, "april" to 4,
        "may" to 5,
        "jun" to 6, "june" to 6,
        "jul" to 7, "july" to 7,
        "aug" to 8, "august" to 8,
        "sep" to 9, "sept" to 9, "september" to 9,
        "oct" to 10, "october" to 10,
        "nov" to 11, "november" to 11,
        "dec" to 12, "december" to 12
    )

    private val folderHints = mapOf(
        "whatsapp" to "WhatsApp",
        "screenshots" to "Screenshots",
        "screenshot" to "Screenshots",
        "downloads" to "Download",
        "download" to "Download",
        "camera" to "DCIM",
        "dcim" to "DCIM",
        "documents" to "Documents"
    )

    private val extMap = mapOf(
        "pdf" to setOf("pdf"),
        "pdfs" to setOf("pdf"),
        "apk" to setOf("apk"),
        "apks" to setOf("apk"),
        "zip" to setOf("zip", "7z", "tar", "zst"),
        "archive" to setOf("zip", "7z", "tar", "zst"),
        "archives" to setOf("zip", "7z", "tar", "zst"),
        "jxl" to setOf("jxl"),
        "doc" to setOf("doc", "docx", "pdf", "txt", "md"),
        "docs" to setOf("doc", "docx", "pdf", "txt", "md"),
        "document" to setOf("doc", "docx", "pdf", "txt", "md"),
        "documents" to setOf("doc", "docx", "pdf", "txt", "md"),
        "video" to setOf("mp4", "mkv", "mov", "webm"),
        "videos" to setOf("mp4", "mkv", "mov", "webm"),
        "audio" to setOf("mp3", "m4a", "wav", "ogg", "opus", "flac"),
        "voice" to setOf("m4a", "ogg", "opus", "wav", "mp3")
    )

    fun parse(rawQuery: String): SearchQuery {
        val tokens = rawQuery.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        var categoryFilter: FileCategory? = null
        var folderHint: String? = null
        var cityHint: String? = null
        var yearHint: Int? = null
        var monthHint: Int? = null
        val extensions = linkedSetOf<String>()
        val remainingTerms = mutableListOf<String>()

        for (raw in tokens) {
            val clean = raw.lowercase(Locale.ROOT).trim(',', '.', '?', '!')
            if (clean.isEmpty()) continue

            val matchedCity = OfflineCityLookup.findCityMatchInText(clean)
            if (matchedCity != null && cityHint == null) {
                cityHint = matchedCity
                continue
            }

            val matchedMonth = monthMap[clean]
            if (matchedMonth != null && monthHint == null) {
                monthHint = matchedMonth
                continue
            }

            val yearCandidate = clean.toIntOrNull()
            if (yearCandidate != null && yearCandidate in 2010..2035 && yearHint == null) {
                yearHint = yearCandidate
                continue
            }

            val matchedFolder = folderHints[clean]
            if (matchedFolder != null && folderHint == null) {
                folderHint = matchedFolder
                continue
            }

            val matchedExts = extMap[clean]
            if (matchedExts != null) {
                extensions.addAll(matchedExts)
                if (clean.startsWith("video")) categoryFilter = FileCategory.VIDEOS
                else if (clean.startsWith("audio") || clean == "voice") categoryFilter = FileCategory.AUDIO
                else if (clean.startsWith("apk")) categoryFilter = FileCategory.APKS
                continue
            }

            remainingTerms += raw
        }

        return SearchQuery(
            rawText = rawQuery,
            ftsTerms = remainingTerms.joinToString(" "),
            categoryFilter = categoryFilter,
            folderHint = folderHint,
            cityHint = cityHint,
            yearHint = yearHint,
            monthHint = monthHint,
            fileExtensions = extensions
        )
    }
}
