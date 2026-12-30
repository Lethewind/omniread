package dev.lethewind.omniread.library

import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Kind
import dev.lethewind.omniread.Progress
import dev.lethewind.omniread.ShelfState
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShelfViewTest {
    private fun book(id: String, title: String, kind: Kind = Kind.PDF, pack: Boolean = false, sample: Boolean = false) =
        Book(id, title, kind, File(id), sample, pack = pack)

    private val books = listOf(
        book("s", "示例", sample = true), book("c", "第10话", Kind.COMIC), book("d", "第2话", Kind.COMIC),
        book("p", "paper"), book("q", "Pack", pack = true),
    )
    private val progress = mapOf("p" to Progress(updated = 5), "c" to Progress(updated = 9, bookmarks = setOf(1)))
    private fun ids(filter: ShelfFilter, sort: ShelfSort, from: List<Book> = books) =
        arrange(from, filter, sort) { progress[it] ?: Progress() }.joinToString("") { it.id }

    @Test fun filtersSelectByUseAndFormat() {
        assertEquals("cp", ids(ShelfFilter.RECENT, ShelfSort.RECENT))
        assertEquals("dc", ids(ShelfFilter.COMICS, ShelfSort.TITLE))
        assertEquals("qps", ids(ShelfFilter.PAPERS, ShelfSort.TITLE))
        assertEquals("q", ids(ShelfFilter.PACKS, ShelfSort.TITLE))
        assertEquals("c", ids(ShelfFilter.MARKED, ShelfSort.FORMAT))
    }

    @Test fun ordersAreTotalAndIndependentOfTheInput() {
        val expected = mapOf(ShelfSort.RECENT to "cpsqd", ShelfSort.TITLE to "qpsdc", ShelfSort.FORMAT to "qpsdc")
        for ((sort, ids) in expected) for (input in listOf(books, books.reversed())) {
            assertEquals("$sort", ids, ids(ShelfFilter.ALL, sort, input))
        }
        val twins = listOf(book("b", "同名"), book("a", "同名"))
        for (sort in ShelfSort.entries) assertEquals("ab", ids(ShelfFilter.ALL, sort, twins))
        assertEquals(ShelfSort.entries.toSet(), generateSequence(ShelfSort.RECENT) { it.next }.take(3).toSet())
    }

    @Test fun percentIsOnlyCompleteOnTheLastPage() {
        assertNull(Progress().percent())
        assertEquals(1, Progress(0, 900).percent())
        assertEquals(99, Progress(998, 1000).percent())
        assertEquals(100, Progress(999, 1000).percent())
        assertEquals(100, Progress(0, 1).percent())
        assertEquals(100, Progress(50, 10).percent())
    }

    @Test fun sortIsRememberedAndOlderRecordsStillLoad() {
        val saved = Json.encodeToString(ShelfState(shelfSort = ShelfSort.FORMAT))
        assertEquals(ShelfSort.FORMAT, Json.decodeFromString<ShelfState>(saved).shelfSort)
        assertEquals(ShelfSort.RECENT, Json.decodeFromString<ShelfState>("{}").shelfSort)
    }
}
