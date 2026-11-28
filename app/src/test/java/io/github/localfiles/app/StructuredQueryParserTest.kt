package io.github.localfiles.app

import io.github.localfiles.app.core.model.FileCategory
import io.github.localfiles.app.core.search.StructuredQueryParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StructuredQueryParserTest {

    @Test
    fun parsesCityMonthYearFolderAndExtensionFromNaturalQuery() {
        val q = StructuredQueryParser.parse("Goa Dec 2025 WhatsApp pdf receipt")
        assertEquals("Goa", q.cityHint)
        assertEquals(12, q.monthHint)
        assertEquals(2025, q.yearHint)
        assertEquals("WhatsApp", q.folderHint)
        assertTrue(q.fileExtensions.contains("pdf"))
        assertEquals("receipt", q.ftsTerms)
    }

    @Test
    fun detectsVideoCategoryAndExtensions() {
        val q = StructuredQueryParser.parse("birthday video 2024")
        assertEquals(FileCategory.VIDEOS, q.categoryFilter)
        assertEquals(2024, q.yearHint)
        assertTrue(q.fileExtensions.contains("mp4"))
        assertEquals("birthday", q.ftsTerms)
    }
}
