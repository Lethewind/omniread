package dev.lethewind.omniread.study

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.LoadParams
import android.graphics.pdf.RenderParams
import android.graphics.pdf.content.PdfPageTextContent
import android.graphics.pdf.models.selection.PageSelection
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.descendants
import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Caption
import dev.lethewind.omniread.ChatServer
import dev.lethewind.omniread.Engine
import dev.lethewind.omniread.Endpoint
import dev.lethewind.omniread.Inference
import dev.lethewind.omniread.Kind
import dev.lethewind.omniread.Note
import dev.lethewind.omniread.Panels
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Progress
import dev.lethewind.omniread.ReaderSession
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.VisionBridge
import dev.lethewind.omniread.comic.ComicView
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

// Robolectric has no PDFium. Keep PdfRenderer.Page and the real Bitmap/Canvas path,
// substituting a square page with two known text runs at the native boundary.
@Implements(className = "android.graphics.pdf.PdfProcessor", isInAndroidSdk = false)
@Suppress("UNUSED_PARAMETER")
class PageProcessor {
    @Implementation fun __constructor__() = Unit
    @Implementation fun create(input: ParcelFileDescriptor, params: LoadParams?) = Unit
    @Implementation fun retainPage(index: Int) = Unit
    @Implementation fun releasePage(index: Int) = Unit
    @Implementation fun ensurePdfDestroyed() { closed++ }
    @Implementation fun getNumPages() = 3
    @Implementation fun getPageWidth(index: Int) = 400
    @Implementation fun getPageHeight(index: Int) = 400

    @Implementation fun getPageTextContents(index: Int): List<PdfPageTextContent> {
        if (index == 2) return listOf(PdfPageTextContent("页眉\n正文片段 $index"))
        return listOf(
            PdfPageTextContent("页眉", listOf(RectF(5f, 5f, 40f, 40f))),
            PdfPageTextContent("正文片段 $index", listOf(RectF(120f, 110f, 210f, 140f))),
        )
    }

    @Implementation fun selectPageText(
        index: Int, start: SelectionBoundary, end: SelectionBoundary,
    ): PageSelection {
        check(start.point == Point(100, 100) && end.point == Point(300, 300))
        return PageSelection(index, start, end, listOf(
            PdfPageTextContent("正文片段 $index", listOf(RectF(120f, 110f, 210f, 140f))),
            PdfPageTextContent("没有定位的页外信息"),
            PdfPageTextContent("跨栏信息", listOf(RectF(120f, 150f, 210f, 160f), RectF(310f, 150f, 390f, 160f))),
            PdfPageTextContent("横跨选区边缘", listOf(RectF(60f, 112f, 130f, 140f))),
        ))
    }

    @Implementation fun renderPage(
        index: Int, bitmap: Bitmap, clip: Rect?, matrix: Matrix?, params: RenderParams, enabled: Boolean,
    ) {
        check(Looper.myLooper() != Looper.getMainLooper())
        Canvas(bitmap).apply {
            if (matrix == null) scale(bitmap.width / 400f, bitmap.height / 400f) else concat(matrix)
            drawRect(100f, 100f, 300f, 300f, Paint().apply { color = Color.BLUE })
        }
        if (bitmap.width == 512) sawTile = true
    }

    companion object {
        @Volatile var closed = 0
        @Volatile var sawTile = false
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [PageProcessor::class])
class StudyReaderTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var session: TestSession
    private lateinit var reader: StudyReader
    private val looper get() = shadowOf(Looper.getMainLooper())

    @Before fun create() {
        PageProcessor.closed = 0
        PageProcessor.sawTile = false
        session = TestSession(folder.root, folder.newFile("study.pdf"))
        reader = StudyReader(RuntimeEnvironment.getApplication(), session)
        reader.goTo(80)
        await { session.progress.total == 3 && PageProcessor.sawTile }
        assertEquals(2, session.progress.page)
    }

    @After fun close() {
        val closedBefore = PageProcessor.closed
        session.scope.cancel()
        reader.close()
        await { PageProcessor.closed > closedBefore }
    }

    private fun layout() {
        fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        reader.measure(exact(1280), exact(862))
        reader.layout(0, 0, 1280, 862)
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            looper.idleFor(50, TimeUnit.MILLISECONDS)
            layout()
            check(System.nanoTime() < deadline) { "界面等待超时，${session.lastMessage}" }
            Thread.sleep(10)
        }
    }

    private fun text(value: String) = reader.descendants.filterIsInstance<TextView>()
        .firstOrNull { it.visibility == View.VISIBLE && (it.text.toString() == value || it.contentDescription == value) }

    private fun tap(label: String) {
        layout()
        val button = checkNotNull(text(label)) { "找不到按钮 $label" }
        assertTrue(button.performClick())
        layout()
    }

    private fun selectCenter() {
        tap("框选")
        val page = reader.descendants.filterIsInstance<StudyPageView>().single()
        fun drag(action: Int, fraction: Float) {
            val x = (page.width - page.height) / 2f + page.height * fraction
            val event = MotionEvent.obtain(0, 1, action, x, page.height * fraction, 0)
            page.dispatchTouchEvent(event)
            event.recycle()
        }
        drag(MotionEvent.ACTION_DOWN, 0.75f)
        drag(MotionEvent.ACTION_MOVE, 0.25f)
        drag(MotionEvent.ACTION_UP, 0.25f)
    }

    @Test fun cropRestoresSelectsAndExportsAfterDismissal() {
        selectCenter()
        tap("选区撕左")
        await { session.shown.size == 1 }
        val pin = session.shown.single()
        assertTrue(pin.leftSide)
        assertEquals(Region(0.25f, 0.25f, 0.75f, 0.75f), pin.region)
        assertEquals(pin.image, File(pin.image).name)
        val saved = File(session.directory, pin.image)
        val crop = BitmapFactory.decodeFile(saved.path)
        assertEquals(2048, crop.width)
        assertEquals(Color.BLUE, crop.getPixel(10, 10))
        crop.recycle()

        reader.close()
        await { PageProcessor.closed == 1 }
        session.shown = emptyList()
        reader = StudyReader(RuntimeEnvironment.getApplication(), session)
        await { session.shown.singleOrNull() == pin }
        reader.goTo(0)
        session.select(pin)
        tap("概括")
        await { text("存为笔记") != null }
        assertTrue(session.prompt.contains("第 3 页") && session.prompt.contains("正文片段 2"))
        assertFalse(session.prompt.contains("页眉"))
        assertFalse(session.prompt.contains("页外"))
        assertFalse(session.prompt.contains("跨栏"))
        assertFalse(session.prompt.contains("选区边缘"))
        assertEquals(Color.BLUE, session.firstPixel)
        tap("存为笔记")
        await { session.progress.notes.isNotEmpty() }
        val note = session.progress.notes.single()
        assertEquals(pin, note.pin)
        assertTrue(note.text.contains("本地摘要") && note.text.contains("正文片段 2"))
        session.jump(pin)
        assertEquals(2, session.progress.page)
        session.dismiss(pin)
        assertTrue(session.shown.isEmpty() && session.progress.pins.isEmpty())
        tap("笔记")
        tap("导出 Markdown · 1 条")
        await { session.markdown.isNotEmpty() }
        val data = session.markdown.substringAfter("data:image/png;base64,").substringBefore(")")
        assertArrayEquals(saved.readBytes(), Base64.getDecoder().decode(data))
    }

    @Test fun thumbnailJumpFullPageRightAndEndpointResponse() {
        reader.goTo(0)
        tap("目录")
        val list = reader.descendants.filterIsInstance<ListView>().single()
        await { list.descendants.filterIsInstance<ImageView>().any { it.drawable != null } }
        list.performItemClick(list.getChildAt(1), 1, 1)
        assertEquals(1, session.progress.page)
        tap("显示")
        tap("暖纸")
        assertTrue(text("暖纸")!!.isSelected && !text("原色")!!.isSelected)
        tap("显示")
        assertTrue(text("暖纸") == null)
        tap("全页撕右")
        await { session.shown.size == 1 }
        val pin = session.shown.single()
        assertFalse(pin.leftSide)
        assertEquals(wholePage, pin.region)
        session.answer = "已收到原图"
        session.select(pin)
        tap("概括")
        await { text("已收到原图") != null }
        assertEquals(Color.WHITE, session.firstPixel)
        assertTrue(session.prompt.contains("页眉"))
        tap("笔记")
        tap("摘录")
        await { session.progress.notes.isNotEmpty() }
        assertEquals(Note(1, "页眉\n正文片段 1", pin), session.progress.notes.single())
    }

    @Test fun modelReceivesRankedTextAndCitationsJumpAndExportMarkdown() {
        ChatServer().use { server ->
            val bridge = VisionBridge()
            bridge.configure(Endpoint(Engine.OPENAI, server.url("/v1").toString(), "paper", "pictures"))
            session.inference = bridge.active
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"结论 [P.1] [P.1] [P.99]"}}]}"""))
            tap("伴读")
            reader.descendants.filterIsInstance<EditText>().single().setText("正文片段")
            tap("提问")
            await { text("[P.1]") != null }
            assertTrue(text("[P.99]") == null)
            assertEquals(1, reader.descendants.filterIsInstance<TextView>().count { it.text == "[P.1]" })
            val request = server.requests.single()
            assertEquals("/v1/chat/completions", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals("paper", body.getString("model"))
            val prompt = body.getJSONArray("messages").getJSONObject(0).getString("content")
            assertTrue(prompt.contains("[P.1]") && prompt.contains("[P.3]"))
            assertTrue(prompt.contains("正文片段 0") && prompt.contains("正文片段 2"))
            assertFalse(prompt.contains("image_url"))
            tap("存为 Markdown")
            await { session.markdown.isNotEmpty() }
            assertTrue(session.markdown.contains("结论 [P.1]"))
            assertFalse(session.markdown.contains("P.99"))
            tap("[P.1]")
            assertEquals(0, session.progress.page)
        }
    }

    @Test fun failedModelSummaryFallsBackToCitedLocalNote() {
        ChatServer().use { server ->
            val bridge = VisionBridge()
            bridge.configure(Endpoint(Engine.OPENAI, server.url("/").toString(), "reader"))
            session.inference = bridge.active
            server.enqueue(MockResponse().setResponseCode(401))
            tap("伴读")
            tap("概括")
            await { text("[P.3]") != null }
            tap("存为笔记")
            await { session.progress.notes.isNotEmpty() }
            val note = session.progress.notes.single().text
            assertTrue(note.contains("本地摘要") && note.contains("正文片段 2") && note.contains("[P.3]"))
            assertEquals(1, server.requests.size)
        }
    }

    @Test fun croppedManualNoteAndTextExcerptDoNotOccupyPanelSlots() {
        reader.goTo(0)
        tap("笔记")
        val editor = reader.descendants.filterIsInstance<EditText>().single()
        editor.setText("先读这一页")
        tap("保存笔记")
        await { session.progress.notes.size == 1 }
        assertTrue(reader.onBack())
        layout()
        selectCenter()
        tap("笔记")
        tap("摘录")
        await { session.progress.notes.size == 2 }
        val (note, excerpt) = session.progress.notes
        assertEquals("先读这一页", note.text)
        assertEquals(wholePage, note.pin?.region)
        assertEquals("正文片段 0", excerpt.text)
        assertEquals(Region(0.25f, 0.25f, 0.75f, 0.75f), excerpt.pin?.region)
        assertTrue(session.progress.pins.isEmpty())
    }

    private class TestSession(override val directory: File, input: File) : ReaderSession, Inference, Panels {
        override val scope = MainScope()
        override val book = Book("fixture", "示例", Kind.PDF, input)
        override var progress = Progress()
        var inference: Inference? = null
        override val ai: Inference get() = inference ?: this
        override val panels = this
        override val engine = Engine.OPENAI
        var shown = emptyList<Pin>()
        lateinit var select: (Pin) -> Unit
        lateinit var jump: (Pin) -> Unit
        lateinit var dismiss: (Pin) -> Unit
        var lastMessage = ""
        var answer: String? = null
        var markdown = ""
        var prompt = ""
        var firstPixel = 0

        override fun report(page: Int, total: Int, comic: ComicView?) {
            progress = progress.copy(page = page, total = total)
        }

        override fun updateCaptions(captions: List<Caption>) = error("Unexpected comic translation")
        override fun updateStudy(pins: List<Pin>, notes: List<Note>) {
            check(Looper.myLooper() == Looper.getMainLooper())
            progress = progress.copy(pins = pins, notes = notes)
        }

        override fun show(
            directory: File, pins: List<Pin>, jump: (Pin) -> Unit, dismiss: (Pin) -> Unit, select: (Pin) -> Unit,
        ) {
            check(directory == this.directory && pins == progress.pins)
            shown = pins
            this.jump = jump
            this.dismiss = dismiss
            this.select = select
        }

        override suspend fun ask(prompt: String, image: Bitmap?): String? {
            this.prompt = prompt
            firstPixel = checkNotNull(image).getPixel(10, 10)
            return answer
        }

        override fun export(name: String, markdown: String) {
            check(name.endsWith(".md") && Looper.myLooper() == Looper.getMainLooper())
            this.markdown = markdown
        }

        override fun close() = Unit
        override fun message(text: String) { lastMessage = text }
        override fun toggleChrome() = Unit
    }
}
