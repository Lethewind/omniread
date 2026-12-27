package dev.lethewind.omniread.library

import android.graphics.Color
import android.net.Uri
import android.util.Size
import dev.lethewind.omniread.Kind
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class BookLibraryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val library by lazy { BookLibrary(app) }
    private val root get() = File(app.filesDir, "library")

    private fun fixture(name: String, bytes: ByteArray) = File(app.cacheDir, name).apply { writeBytes(bytes) }

    @Test
    fun archiveIsPrivateNaturallyPagedAndCanBeReopenedAfterSourceDeletion() = runBlocking {
        val data = archive(
            "v10/page1.png" to image(100),
            "v2/page10.png" to image(90),
            "__MACOSX/._thumb.png" to byteArrayOf(1),
            "v2/.preview.png" to byteArrayOf(2),
            "v2/page2.PNG" to image(60),
            "ComicInfo.xml" to "<ComicInfo/>".toByteArray(),
        )
        val source = fixture("星图.ZIP", data)
        val book = library.importFile(Uri.fromFile(source))
        assertEquals("星图", book.title)
        assertEquals(Kind.COMIC, book.kind)
        assertFalse(book.sample)
        assertNotEquals(source, book.file)
        assertTrue(source.delete())
        val restored = BookLibrary(app).books().single { it.id == book.id }
        assertEquals(book, restored)
        val pages = library.openComic(restored)
        pages.use {
            assertEquals(3, it.count)
            assertEquals(listOf(60, 90, 100), (0 until it.count).map { page -> it.size(page).width })
            assertEquals(Size(60, 30), it.size(0))
            val bitmap = it.decode(1, 45)
            assertEquals(45, bitmap.width)
            bitmap.recycle()
            assertThrows(IllegalArgumentException::class.java) { it.size(-1) }
            assertThrows(IllegalArgumentException::class.java) { it.decode(3, 10) }
            assertThrows(IllegalArgumentException::class.java) { it.decode(0, 0) }
        }
        assertThrows(IllegalStateException::class.java) { pages.size(0) }
        val cover = library.cover(restored, 20)
        assertEquals(20, cover.width)
        assertEquals(10, cover.height)
        assertEquals(Color.RED, cover.getPixel(0, 0))
        cover.recycle()
    }

    @Test
    fun metadataSurvivesRescanUpgradesOldCopiesAndDeletionProtectsSamples() = runBlocking {
        val data = archive("10.png" to image(90), "2.png" to image(40))
        val original = fixture("物语.cbz", data)
        val added = library.importFile(Uri.fromFile(original))
        assertEquals(2, added.pageCount)
        assertEquals(listOf("2.png", "10.png"), BookIndex.pages(added))
        assertEquals(40, BookIndex.cover(added, 800)?.width)
        assertTrue(File(added.file.parent, "index").deleteRecursively())
        val books = BookLibrary(app).books()
        assertEquals(added, books.single { it.id == added.id })
        assertEquals(listOf("2.png", "10.png"), BookIndex.pages(added))
        val sample = books.first { it.sample }
        assertTrue(runCatching { library.remove(sample) }.isFailure)
        assertTrue(runCatching { library.remove(sample.copy(sample = false)) }.isFailure)
        assertTrue(runCatching { library.remove(added.copy(id = "../library")) }.isFailure)
        library.remove(added)
        library.remove(added)
        assertTrue(original.readBytes().contentEquals(data))
        assertFalse(added.file.exists())
        assertEquals(books.filter { it.sample }, BookLibrary(app).books())
    }

    @Test
    @Config(shadows = [dev.lethewind.omniread.study.PageProcessor::class])
    fun pdfIndexUsesRealRendererTextRunsAndSurvivesSourceLoss() = runBlocking {
        val original = fixture("paper.pdf", pdf())
        val book = library.importFile(Uri.fromFile(original))
        assertTrue(original.delete())
        val read = BookLibrary(app).books().single { it.id == book.id }
        assertEquals(3, read.pageCount)
        assertEquals("页眉\n正文片段 1", BookIndex.pages(read)[1])
        assertEquals(800, BookIndex.cover(read, 800)?.height)
    }

    @Test
    fun repeatedConcurrentImageImportsShareOneCompleteBook() = runBlocking {
        val uri = Uri.fromFile(fixture("图.png", image(75)))
        val books = List(4) { async { BookLibrary(app).importFile(uri) } }.awaitAll()
        val book = books.distinct().single()
        assertEquals(listOf(book.id), root.list().orEmpty().toList())
        library.openComic(book).use {
            assertEquals(1, it.count)
            assertEquals(Size(75, 30), it.size(0))
            val bitmap = it.decode(0, 500)
            assertEquals(75, bitmap.width)
            bitmap.recycle()
        }
    }

    @Test
    fun missingSamplesAreOptionalAndPresentSamplesAreInitializedOnlyOnce() {
        val store = BookStore(File(app.cacheDir, "samples-test"))
        assertTrue(store.books { throw FileNotFoundException() }.isEmpty())
        val assets = mapOf(
            "samples/comic.cbz" to archive("p.png" to image(40)),
            "samples/paper.pdf" to pdf(),
        )
        val books = store.books { assets.getValue(it).inputStream() }
        assertEquals(setOf("星降る図書館", "Offline Reading on Spatial Devices"), books.map { it.title }.toSet())
        assertTrue(books.all { it.sample && it.file.isFile })
        assertEquals(Kind.PDF, books.single { it.id == "sample-paper" }.kind)
        assertEquals(Kind.COMIC, books.single { it.id == "sample-comic-2" }.kind)
        assertEquals(books, store.books { error("Already copied") })
    }

    @Test
    fun retiredSampleIsReplacedWithoutTouchingImportedBooks() {
        val folder = File(app.cacheDir, "retired-test")
        val store = BookStore(folder)
        val mine = store.importBooks { add("我的漫画") { it.write(image(50)) } }.single()
        File(folder, "sample-comic").mkdirs()
        File(folder, "sample-comic/title.txt").writeText("旧示例")
        File(folder, "sample-comic/book.cbz").writeBytes(archive("old.png" to image(30)))
        val assets = mapOf("samples/comic.cbz" to archive("p.png" to image(40)), "samples/paper.pdf" to pdf())
        val books = store.books { assets.getValue(it).inputStream() }
        assertEquals(setOf("sample-comic-2", "sample-paper", mine.id), books.map { it.id }.toSet())
        assertFalse(File(folder, "sample-comic").exists())
        assertTrue(mine.file.isFile)
    }

    /** The archive that ships in the app, read through the same code as any imported comic. */
    @Test
    fun bundledComicHasFiveUniformPagesAndEightBalloons() = runBlocking {
        val book = library.books().single { it.id == "sample-comic-2" }
        assertTrue(book.file.length() in 1_000_000L..2_000_000L)
        library.openComic(book).use { pages ->
            assertEquals(5, pages.count)
            for (page in 0 until pages.count) assertEquals(Size(1200, 1600), pages.size(page))
        }
        val lines = Json.parseToJsonElement(app.assets.open("samples/comic.json").bufferedReader().use { it.readText() }).jsonArray
        assertEquals(listOf(1, 1, 2, 2, 3, 3, 4, 4), lines.map { it.jsonObject.getValue("page").jsonPrimitive.int })
        assertEquals(
            listOf(
                "今晚的图书馆，比平时更安静呢。", "这本古书里，夹着一张星图……", "仿佛整片夜空，都沉睡在书页之中。",
                "下一页里，会有怎样的星星在等着呢？", "夜风变得有些凉了呢。", "……你看，书页自己翻开了。",
                "星辰正升起，比城市的灯火还要高。", "就今晚，我们在这里静静读下去吧。",
            ),
            lines.map { it.jsonObject.getValue("zh").jsonPrimitive.content },
        )
    }

    @Test
    @Config(shadows = [PdfFixtureRenderer::class, PdfFixturePage::class])
    fun pdfNeedsAReadableFirstPageAndRendersToScale() = runBlocking {
        val source = fixture("Paper.pdf", pdf())
        val book = library.importFile(Uri.fromFile(source))
        assertEquals(Kind.PDF, book.kind)
        val cover = library.cover(book, 120)
        assertEquals(80, cover.width)
        assertEquals(120, cover.height)
        assertEquals(Color.BLUE, cover.getPixel(40, 60))
        cover.recycle()
        assertTrue(runCatching { library.openComic(book) }.exceptionOrNull() is IllegalArgumentException)
        source.writeText("%PDF-1.7\n%%EOF")
        assertTrue(runCatching { library.importFile(Uri.fromFile(source)) }.exceptionOrNull() is IOException)
        assertEquals(listOf(book.id), root.list().orEmpty().toList())
    }

    @Test
    fun invalidImageEmptyArchiveAndBadLaterPageLeaveNothing() = runBlocking {
        val files = listOf(
            fixture("empty.jpg", byteArrayOf()),
            fixture("bad.png", byteArrayOf(1, 2, 3)),
            fixture("no-images.cbz", archive("note.txt" to byteArrayOf(4))),
            fixture("bad.zip", archive("1.jpg" to image(20), "2.jpg" to byteArrayOf(3))),
        )
        for (file in files) {
            val error = runCatching { library.importFile(Uri.fromFile(file)) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertTrue(root.list().orEmpty().isEmpty())
        }
    }

    @Test
    fun lengthLimitsAndMidBatchErrorsCleanUpStaging() {
        val store = BookStore(root)
        val original = image(40)
        val book = store.importBooks { add("原书") { it.write(original) } }.single()
        assertThrows(IOException::class.java) {
            store.importBooks {
                add("重复") { it.write(original) }
                add("新书") { it.write(image(35)) }
                add("未完成") { original.inputStream().copyChecked(it, MAX_IMAGE_BYTES, original.size + 1L) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.importBooks { add("超限") { original.inputStream().copyChecked(it, 3) } }
        }
        assertEquals(listOf(book.id), root.list().orEmpty().toList())
        assertTrue(book.file.readBytes().contentEquals(original))
    }
}
