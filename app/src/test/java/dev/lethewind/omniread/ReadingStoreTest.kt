package dev.lethewind.omniread

import dev.lethewind.omniread.comic.ComicView
import dev.lethewind.omniread.comic.Options
import dev.lethewind.omniread.comic.ReadingMode
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReadingStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rapidChangesSurviveReopeningAndDoNotOverwriteOtherBooks() = runBlocking {
        val root = temp.newFolder()
        val store = ReadingStore { root }
        assertEquals(ShelfState(), store.load())
        val source = Source("藏书", "https://example.org/books/", Protocol.WEBDAV)
        store.update { it.copy(sources = listOf(source)) }
        val pin = Pin("figure", 2, Region(.1f, .3f, .6f, .9f), "figure.png", false)
        store.changeBook("paper") { it.copy(pins = listOf(pin), notes = listOf(Note(2, "对照", pin))) }
        val caption = Caption(0, pin.region, "ありがとう", "谢谢")
        val view = ComicView(Options(ReadingMode.STRIP, rtl = false), .45f)
        store.changeBook("comic") { it.copy(captions = listOf(caption), comic = view) }
        repeat(80) { index ->
            store.changeBook("comic") { it.copy(page = index, total = 80, bookmarks = setOf(3, 8)) }
        }
        val saved = File(root, "reading.json")
        withTimeout(5000) {
            while (runCatching { Json.decodeFromString<ShelfState>(saved.readText()) }.getOrNull() != store.state) {
                delay(20)
            }
        }
        val reopened = ReadingStore { root }.load()
        assertEquals(store.state, reopened)
        assertEquals(79, reopened.reading("comic").page)
        assertEquals(caption, reopened.reading("comic").captions.single())
        assertEquals(view, reopened.reading("comic").comic)
        assertEquals(setOf(3, 8), reopened.reading("comic").bookmarks)
        assertEquals(pin, reopened.reading("paper").notes.single().pin)
        assertTrue(reopened.reading("paper").updated > 0L)
    }

    @Test fun damagedSnapshotCanBeReplacedWithoutLosingTheOriginal() = runBlocking {
        val root = temp.newFolder()
        val broken = """{"progress":"""
        File(root, "reading.json").writeText(broken)
        val store = ReadingStore { root }
        assertEquals(ShelfState(), store.load())
        assertTrue(store.recovered)
        val archive = root.listFiles()!!.single { it.name.startsWith("reading-damaged-") }
        assertEquals(broken, archive.readText())
    }

    @Test fun supportsOlderSnapshotsWithUnknownFields() = runBlocking {
        val root = temp.newFolder()
        File(root, "reading.json").writeText("""{"progress":{"legacy":{"page":7,"extra":true}}}""")
        assertEquals(Progress(page = 7), ReadingStore { root }.load().reading("legacy"))
    }

    @Test fun bookmarkTogglesPersistWithoutTouchingNotes() = runBlocking {
        val root = temp.newFolder()
        val store = ReadingStore { root }
        store.load()
        store.changeBook("paper") { it.copy(page = 4, total = 9, notes = listOf(Note(1, "对照"))) }
        for (page in listOf(4, 7, 4, 2)) store.changeBook("paper") { it.withBookmark(page) }
        withTimeout(5000) {
            val saved = File(root, "reading.json")
            while (runCatching { Json.decodeFromString<ShelfState>(saved.readText()) }.getOrNull() != store.state) delay(20)
        }
        val reopened = ReadingStore { root }.load().reading("paper")
        assertEquals(setOf(2, 7), reopened.bookmarks)
        assertEquals(4, reopened.page)
        assertEquals("对照", reopened.notes.single().text)
    }
}
