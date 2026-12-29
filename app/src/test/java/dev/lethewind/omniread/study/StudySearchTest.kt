package dev.lethewind.omniread.study

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudySearchTest {
    private fun search(query: String, vararg pages: String) = runBlocking {
        searchPages(query, pages.size) { PageText(text = pages[it]) }
    }

    private fun SearchHit.matched() = snippet.substring(match)

    @Test fun reportsEachPageOnceWithItsCountAndFirstMatch() {
        val result = search("coral", "Coral reefs. CORAL cover.", "Nothing here", "The coral grew.")
        assertEquals(listOf(0 to 2, 2 to 1), result.hits.map { it.page to it.count })
        assertEquals("Coral", result.hits.first().matched())
        assertEquals("The coral grew.", result.hits.last().snippet)
        assertEquals("2 页 · 共 3 处", result.summary)
    }

    @Test fun snippetPrefersTheBodyOverTheRunningHeader() {
        val hit = search("coral", "Coral notes 3\nBleaching of coral reefs").hits.single()
        assertEquals(2, hit.count)
        assertEquals("coral", hit.matched())
        assertEquals("Coral", search("coral", "Coral notes 3\nNothing else").hits.single().matched())
    }

    @Test fun seesThroughLineBreaksHyphensAndLigatures() {
        assertEquals("geometry", search("geometry", "The geome-\r\ntry of a page").hits.single().matched())
        assertEquals("geometry", search("geometry", "The geome\uFFFE\ntry of a page").hits.single().matched())
        assertEquals(1, search("dual-column", "a dual-\ncolumn paper").hits.size)
        assertEquals("spatial reading", search("spatial  reading", "Offline spatial\nreading").hits.single().matched())
        assertEquals(1, search("珊瑚覆盖率", "观测到珊瑚覆\n盖率上升").hits.size)
        assertEquals(1, search("first", "The \uFB01rst page").hits.size)
        assertTrue(search("theme", "read the\nmethod").hits.isEmpty())
    }

    @Test fun punctuationIsLiteral() {
        assertEquals(1, search("f(x)", "where f(x) = 1").hits.size)
        assertTrue(search("a.c", "abc").hits.isEmpty())
        assertTrue(search(".*", "anything").hits.isEmpty())
        assertEquals(1, search("[P.1]", "see [P.1]").hits.size)
        assertNull(searchPattern("  "))
    }

    @Test fun longPagesGiveAShortSnippetAroundTheMatch() {
        val hit = search("needle", "word ".repeat(200) + "needle" + " tail".repeat(200)).hits.single()
        assertTrue(hit.snippet.length < 120)
        assertTrue(hit.snippet.startsWith("…") && hit.snippet.endsWith("…"))
        assertEquals("needle", hit.matched())
    }

    @Test fun scannedPagesAreReportedInsteadOfCountingAsNoMatch() {
        assertEquals("没有可检索的文字，这可能是扫描文档", search("a", "", " ").summary)
        val partial = search("missing", "some text", "")
        assertEquals("没有找到「missing」 · 1 页没有文字，未检索", partial.summary)
        assertFalse(search("missing", "some text").summary.contains("未检索"))
    }
}
