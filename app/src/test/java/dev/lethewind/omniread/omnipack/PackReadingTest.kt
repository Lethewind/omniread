package dev.lethewind.omniread.omnipack

import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.descendants
import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Caption
import dev.lethewind.omniread.comic.ComicView
import dev.lethewind.omniread.Engine
import dev.lethewind.omniread.Inference
import dev.lethewind.omniread.Note
import dev.lethewind.omniread.Panels
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Progress
import dev.lethewind.omniread.ReaderSession
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.SamplePageShadow
import dev.lethewind.omniread.SamplePdfShadow
import dev.lethewind.omniread.library.BookLibrary
import dev.lethewind.omniread.study.SourcePage
import dev.lethewind.omniread.study.StudyDocument
import dev.lethewind.omniread.study.StudyPageView
import dev.lethewind.omniread.study.StudyReader
import dev.lethewind.omniread.study.searchPages
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [SamplePdfShadow::class, SamplePageShadow::class])
open class PackReadingTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private val columns = layoutJson(Sample.pdf, pages = listOf(
        listOf(
            TestBlock("header", -1, .1f, .02f, .9f, .05f, "running header"),
            TestBlock("title", -1, .1f, .06f, .9f, .1f, "Paper Title"),
            TestBlock("paragraph", 0, .1f, .2f, .45f, .4f, "left column"),
            TestBlock("paragraph", 1, .55f, .2f, .9f, .4f, "right column"),
        ),
        listOf(TestBlock("heading", 0, .1f, .1f, .45f, .15f, "Method")),
        emptyList(),
    ))

    private fun import(bytes: ByteArray = pack(layout = columns)): Book = runBlocking {
        val file = File(app.cacheDir, "columns.omnipack").apply { writeBytes(bytes) }
        BookLibrary(app).importFile(Uri.fromFile(file))
    }

    private fun <T> open(book: Book, usePack: Boolean = true, block: suspend (StudyDocument) -> T): T = runBlocking {
        val document = StudyDocument(book, File(app.filesDir, "study-test"), app.assets, usePack = usePack)
        try {
            assertEquals(3, document.open())
            block(document)
        } finally {
            document.close()
        }
    }

    @Test fun textSearchSelectionAndOutlineComeFromTheLayout() = open(import()) { document ->
        assertTrue(document.hasTextSource)
        val page = document.text(SourcePage(0))
        assertEquals("Paper Title", page.title)
        assertEquals("Paper Title\nleft column\nright column", page.text)
        assertEquals(listOf(0), searchPages("right column", 3) { document.text(SourcePage(it)) }.hits.map { it.page })
        assertTrue(searchPages("running", 3) { document.text(SourcePage(it)) }.hits.isEmpty())
        // Mostly the left column, grazing all of the right one's left edge.
        assertEquals("left column", document.text(SourcePage(0, Region(.05f, .15f, .8f, .45f))).text)
        assertEquals("right column", document.text(SourcePage(0, Region(.3f, .15f, .95f, .45f))).text)
        // Nothing of the layout inside: the previous extraction answers (empty in this fixture).
        assertEquals("", document.text(SourcePage(0, Region(.1f, .7f, .9f, .9f))).text)
        assertEquals("", document.text(SourcePage(2)).text)
        assertEquals(listOf("Paper Title", "Method"), document.outline.map { it.text })
        assertEquals(1, document.outline.last().page)
    }

    @Test fun searchHitsAreLocatedInTheirOwnColumn() = open(import()) { document ->
        assertEquals(listOf(Region(.55f, .2f, .9f, .4f)), document.locate(0, "right column"))
        assertEquals(listOf(Region(.1f, .2f, .45f, .4f), Region(.55f, .2f, .9f, .4f)), document.locate(0, "COLUMN"))
    }

    @Test fun switchedOffTheBookReadsAsAPlainPdfAndOnRestoresIt() {
        val book = import()
        open(book, usePack = false) {
            assertNull(it.layout)
            assertNull(it.brief)
            assertTrue(it.outline.isEmpty())
            assertEquals("", it.text(SourcePage(0)).text)
        }
        open(book) {
            assertNotNull(it.layout)
            assertNotNull(it.brief)
        }
    }

    @Test fun citationsResolveToBlocksAndMissingOnesAreNotNavigable() = open(import(Sample.bytes)) { document ->
        val brief = document.brief!!
        val cited = document.cite(brief.refs.first())
        assertEquals(0, cited.ref.page)
        assertNotNull(cited.region)
        assertTrue(cited.excerpt.startsWith("Offline Reading"))
        assertNull(document.cite(OmniPack.Ref("", 0, "nope")).region)
        assertNull(document.cite(OmniPack.Ref("", 99, "p0_b1")).region)
    }

    private class Session(override val book: Book, override val directory: File) : ReaderSession, Inference, Panels {
        override val scope = MainScope()
        override var progress = Progress()
        override val ai: Inference get() = this
        override val panels = this
        override val engine = Engine.OFFLINE
        var messages = mutableListOf<String>()
        var archive: File? = null
        var chosen: Uri? = null
        override fun report(page: Int, total: Int, comic: ComicView?) { progress = progress.copy(page = page, total = total) }
        override fun toggleBookmark(page: Int) = Unit
        override fun updateCaptions(captions: List<Caption>) = Unit
        override fun updateStudy(pins: List<Pin>, notes: List<Note>) { progress = progress.copy(pins = pins, notes = notes) }
        override fun show(directory: File, pins: List<Pin>, jump: (Pin) -> Unit, dismiss: (Pin) -> Unit, select: (Pin) -> Unit) = Unit
        override suspend fun ask(prompt: String, image: android.graphics.Bitmap?): String? = null
        override fun export(name: String, markdown: String) = Unit
        override fun exportNotesArchive(name: String, archive: File) {
            assertTrue(name.endsWith(".omninotes.zip"))
            this.archive = File(directory, name).also { archive.copyTo(it, overwrite = true) }
        }
        override fun pickNotesArchive(picked: (Uri) -> Unit) = picked(checkNotNull(chosen))
        override fun close() = Unit
        override fun message(text: String) { messages += text }
        override fun toggleChrome() = Unit
    }

    private class Ui(val reader: StudyReader, val session: Session) {
        private fun layout() {
            fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            reader.measure(exact(1280), exact(862))
            reader.layout(0, 0, 1280, 862)
        }

        fun find(value: String) = reader.descendants.filterIsInstance<TextView>().firstOrNull {
            it.visibility == View.VISIBLE && (it.text.toString().startsWith(value) || it.contentDescription == value)
        }

        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (true) {
                shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
                layout()
                if (condition()) return
                check(System.nanoTime() < deadline) { "界面等待超时 ${session.messages}" }
                Thread.sleep(10)
            }
        }

        fun tap(label: String) {
            await { find(label) != null }
            assertTrue(find(label)!!.performClick())
            layout()
        }
    }

    private fun reading(session: Session, block: Ui.() -> Unit) {
        val ui = Ui(StudyReader(app, session), session)
        try {
            ui.await { session.progress.total == 3 }
            ui.block()
        } finally {
            session.scope.cancel()
            ui.reader.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun briefSectionListsReferencesThatJumpToThePageAndRegion() {
        val brief = String(Sample.brief).replace("/p0/p0_b1", "/p1/p1_b0").toByteArray()
        val book = import(pack(layout = columns, brief = brief))
        reading(Session(book, File(app.filesDir, "brief").apply { mkdirs() })) {
            tap("简报")
            await { find("知识简报") != null }
            assertNotNull(find("Coordinate-Preserving"))
            tap("第 2 页 · Method")
            await { session.progress.page == 1 }
            val page = reader.descendants.filterIsInstance<StudyPageView>().single()
            assertEquals(Region(.1f, .1f, .45f, .15f), page.region)
            await { page.spots.isNotEmpty() }
            assertEquals(listOf(page.region), page.spots)
            await { page.spots.isEmpty() }
            assertEquals("the selection outlives the mark", Region(.1f, .1f, .45f, .15f), page.region)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun aLongOutlineRecyclesRowsAndLongEntriesKeepTheirPageNumber() {
        val long = "A Very Long Section Heading That Cannot Possibly Fit On One Line Of The Sidebar And Would Not Even Fit On Two Of Them However Wide The Window Is Made"
        val layout = layoutJson(Sample.pdf, pages = listOf(
            (0 until 600).map { TestBlock("heading", 0, .1f, .1f, .45f, .15f, "$long $it") }, emptyList(), emptyList(),
        ))
        val book = import(pack(layout = layout))
        reading(Session(book, File(app.filesDir, "outline").apply { mkdirs() })) {
            tap("目录")
            await { reader.descendants.filterIsInstance<ListView>().any { it.childCount > 0 } }
            val list = reader.descendants.filterIsInstance<ListView>().single()
            assertEquals(600, list.adapter.count)
            assertTrue("${list.childCount}", list.childCount < 40)
            val row = list.getChildAt(0) as TextView
            assertTrue("${row.text}", row.text.startsWith("第 1 页 · "))
            assertEquals(2, row.layout.lineCount)
            assertTrue(row.layout.getEllipsisCount(1) > 0)
        }
    }

    @Test fun notesLeaveAndComeBackThroughTheButtonsExactlyOnce() {
        val book = import()
        val directory = File(app.filesDir, "notes").apply { mkdirs() }
        val notes = listOf(
            Note(0, "左栏的想法", Pin("a", 0, Region(.1f, .2f, .45f, .4f), "study-a.png", true)),
            Note(1, "整页批注"),
            Note(1, "整页批注"),
        )
        File(directory, "study-a.png").writeBytes(dev.lethewind.omniread.library.image(40))
        val first = Session(book, directory).apply { progress = Progress(notes = notes) }
        reading(first) {
            tap("笔记")
            tap("导出 .omninotes.zip")
            await { first.archive != null }
        }
        val archive = first.archive!!
        // Left for the cross-implementation check.
        archive.copyTo(File(Exchange.directory, "omniread/sample.omninotes.zip"), overwrite = true)
        val second = Session(book, File(app.filesDir, "other").apply { mkdirs() }).apply { chosen = Uri.fromFile(archive) }
        reading(second) {
            tap("笔记")
            tap("导入 .omninotes.zip")
            await { second.progress.notes.size == 2 }
            await { "批注导入完成：新增 2 条，合并 0 条，跳过 1 条" in second.messages }
            assertEquals(notes.distinct().map { it.page to it.text }, second.progress.notes.map { it.page to it.text })
            val pin = second.progress.notes.first().pin!!
            assertEquals(notes.first().pin!!.region, pin.region)
            assertTrue(File(second.directory, pin.image).length() > 0)
            assertNull(second.progress.notes.last().pin)
            tap("导入 .omninotes.zip")
            await { "这些批注已经在本书中，跳过 3 条" in second.messages }
            assertEquals(2, second.progress.notes.size)
        }
    }
}
