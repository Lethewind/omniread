package dev.lethewind.omniread.study

import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.LoadParams
import android.graphics.pdf.RenderParams
import android.graphics.pdf.content.PdfPageTextContent
import android.graphics.pdf.models.PageMatchBounds
import android.graphics.pdf.models.selection.PageSelection
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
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
import dev.lethewind.omniread.withBookmark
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

    // The last page behaves like current platforms: one run for the whole page, and boxes
    // only for a selection. Two pieces share a row there, so words and boxes do not pair up.
    private val pieces = listOf(
        "页眉" to RectF(5f, 5f, 40f, 40f),
        "正文片段 2" to RectF(120f, 110f, 210f, 140f),
        "本栏结论" to RectF(120f, 150f, 210f, 160f),
        "跨栏信息" to RectF(310f, 150f, 390f, 160f),
        "手抖边缘" to RectF(99f, 170f, 299f, 180f),
        "横跨选区边缘" to RectF(60f, 190f, 130f, 200f),
    )
    private val lastPage = "页眉\n正文片段 2\n本栏结论 跨栏信息\n手抖边缘\n横跨选区边缘"

    @Implementation fun getPageTextContents(index: Int): List<PdfPageTextContent> {
        if (scanned) return emptyList()
        if (index == 2) return listOf(PdfPageTextContent(lastPage))
        return listOf(
            PdfPageTextContent("页眉", listOf(RectF(5f, 5f, 40f, 40f))),
            PdfPageTextContent("正文片段 $index", listOf(RectF(120f, 110f, 210f, 140f))),
        )
    }

    @Implementation fun selectPageText(
        index: Int, start: SelectionBoundary, end: SelectionBoundary,
    ): PageSelection {
        check(index == 2)
        val from = start.point
        val to = end.point
        val content = if (from == null || to == null) {
            check(start.index == 0 && end.index == lastPage.length)
            PdfPageTextContent(lastPage, pieces.map { it.second })
        } else {
            val (text, box) = pieces.single { (_, box) -> from.y == to.y && box.contains((from.x + to.x) / 2f, from.y.toFloat()) }
            PdfPageTextContent(text, listOf(box))
        }
        return PageSelection(index, start, end, listOf(content))
    }

    @Implementation fun searchPageText(index: Int, query: String): List<PageMatchBounds> {
        check(index == 2)
        return pieces.filter { query in it.first }.map { (text, box) -> PageMatchBounds(listOf(box), lastPage.indexOf(text)) }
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
        renders += index to bitmap.width
    }

    companion object {
        @Volatile var closed = 0
        @Volatile var sawTile = false
        val renders = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, Int>>()
        @Volatile var scanned = false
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
        PageProcessor.renders.clear()
        PageProcessor.scanned = false
        session = TestSession(folder.root, folder.newFile("study.pdf"))
        reader = StudyReader(RuntimeEnvironment.getApplication(), session)
        session.bookmarked = { reader.bookmarksChanged() }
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
        assertTrue(session.prompt.contains("本栏结论") && session.prompt.contains("手抖边缘"))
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

    @Test fun searchListsPagesAndKeepsItsPlaceAfterAJump() {
        tap("检索")
        tap("查找")
        assertEquals("请输入要查找的关键词", session.lastMessage)
        reader.descendants.filterIsInstance<EditText>().single().setText("正文片段")
        tap("查找")
        await { text("3 页 · 共 3 处") != null }
        val list = reader.descendants.filterIsInstance<ListView>().single()
        await { list.childCount == 3 }
        assertTrue(list.getChildAt(1).let { it as android.view.ViewGroup }.descendants
            .any { (it as? TextView)?.text?.toString() == "页眉 正文片段 1" })
        list.performItemClick(list.getChildAt(1), 1, 1)
        assertEquals(1, session.progress.page)
        assertTrue("room for list and page", text("3 页 · 共 3 处") != null)
        tap("书签")
        tap("检索")
        assertTrue("results survive a change of tab", text("3 页 · 共 3 处") != null)
        reader.descendants.filterIsInstance<EditText>().single().setText("不存在")
        tap("查找")
        await { text("没有找到「不存在」") != null }
    }

    private val sheet get() = reader.descendants.filterIsInstance<StudyPageView>().single()

    private fun settle() = repeat(20) {
        looper.idleFor(50, TimeUnit.MILLISECONDS)
        Thread.sleep(10)
    }

    private fun openHit(position: Int) {
        tap("检索")
        reader.descendants.filterIsInstance<EditText>().single().setText("正文片段")
        tap("查找")
        await { text("3 页 · 共 3 处") != null }
        val list = reader.descendants.filterIsInstance<ListView>().single()
        await { list.childCount == 3 }
        list.performItemClick(list.getChildAt(position), position, position.toLong())
        await { sheet.spots.isNotEmpty() }
    }

    @Test fun searchHitIsMarkedBrieflyWithoutBecomingASelection() {
        val words = Region(.3f, .275f, .525f, .35f)
        openHit(1)
        assertEquals(listOf(words), sheet.spots)
        assertEquals(null, sheet.region)
        looper.idleFor(Spotlight.DURATION + 100, TimeUnit.MILLISECONDS)
        assertTrue(sheet.spots.isEmpty())
        // The last page reports its text without boxes, so the platform search answers.
        openHit(2)
        assertEquals(listOf(words), sheet.spots)
    }

    @Test fun turningThePageOrFramingRemovesTheMarkAtOnce() {
        openHit(1)
        assertTrue(reader.handleKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)))
        assertTrue(sheet.spots.isEmpty())
        assertEquals(0, session.progress.page)
        settle()
        assertTrue("a turn marks nothing", sheet.spots.isEmpty())
        openHit(1)
        selectCenter()
        assertTrue(sheet.spots.isEmpty())
        assertEquals(Region(.25f, .25f, .75f, .75f), sheet.region)
        settle()
        assertTrue(sheet.spots.isEmpty())
    }

    @Test fun aMarkStillBeingLocatedNeverAppearsAfterLeavingThePage() {
        val answer = kotlinx.coroutines.CompletableDeferred<List<Region>>()
        sheet.spotlight { answer.await() }
        reader.goTo(0)
        answer.complete(listOf(Region(.1f, .1f, .2f, .2f)))
        settle()
        assertTrue(sheet.spots.isEmpty())
        sheet.spotlight { error("unreadable") }
        settle()
        assertTrue(sheet.spots.isEmpty())
    }

    @Test fun theDrawnMarkLiesOnTheTextAtEachZoom() {
        val words = Region(.3f, .275f, .525f, .35f)
        val page = sheet
        val width = page.width
        val height = page.height
        fun capture(): IntArray {
            val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            page.draw(Canvas(image))
            return IntArray(width * height).also { image.getPixels(it, 0, width, 0, 0, width, height) }
        }
        for ((percentage, factor) in listOf(100 to 1f, 125 to 1.25f, 150 to 1.2f)) {
            page.zoom(factor)
            settle()
            assertEquals(percentage, page.percentage)
            val plain = capture()
            page.spotlight { listOf(words) }
            looper.idleFor(200, TimeUnit.MILLISECONDS)
            val marked = capture()
            val changed = plain.indices.filter { plain[it] != marked[it] }
            assertTrue(changed.isNotEmpty())
            // The square sheet stays centred. The frame is drawn six pixels outside the words.
            fun x(value: Float) = width / 2f + (value - .5f) * height * percentage / 100
            fun y(value: Float) = height / 2f + (value - .5f) * height * percentage / 100
            assertEquals(x(words.left) - 6, changed.minOf { it % width }.toFloat(), 1.5f)
            assertEquals(x(words.right) + 6, changed.maxOf { it % width } + 1f, 1.5f)
            assertEquals(y(words.top) - 6, changed.minOf { it / width }.toFloat(), 1.5f)
            assertEquals(y(words.bottom) + 6, changed.maxOf { it / width } + 1f, 1.5f)
            looper.idleFor(Spotlight.DURATION, TimeUnit.MILLISECONDS)
        }
    }

    @Test fun neighboursAreRenderedAheadSoATurnDrawsAtOnce() {
        reader.goTo(1)
        await { listOf(0, 2).all { page -> PageProcessor.renders.count { it.first == page && it.second != 1120 } >= 4 } }
        settle()
        val before = PageProcessor.renders.size
        reader.goTo(2)
        // Nothing has run on the looper since the turn.
        val image = Bitmap.createBitmap(sheet.width, sheet.height, Bitmap.Config.ARGB_8888)
        sheet.draw(Canvas(image))
        assertEquals(Color.BLUE, image.getPixel(sheet.width / 2, sheet.height / 2))
        settle()
        assertEquals("a visited page is not rendered twice", before, PageProcessor.renders.size)
        sheet.zoom(1.5f)
        await { PageProcessor.renders.size > before }
        settle()
        assertTrue(PageProcessor.renders.drop(before).all { it.first == 2 })
    }

    @Test fun swipesTurnAZoomedPageOnlyFromItsEdge() {
        val page = reader.descendants.filterIsInstance<StudyPageView>().single()
        reader.goTo(0)
        // A page needs its size before it can zoom.
        await { page.zoom(4f); page.percentage == 400 }
        page.resetZoom()
        var clock = android.os.SystemClock.uptimeMillis()
        fun swipe(distance: Float) {
            val start = clock
            fun send(action: Int, step: Int) {
                val event = MotionEvent.obtain(start, start + step * 10L, action, page.width / 2f + distance * step / 8, 300f, 0)
                page.dispatchTouchEvent(event)
                event.recycle()
            }
            send(MotionEvent.ACTION_DOWN, 0)
            for (step in 1..8) send(MotionEvent.ACTION_MOVE, step)
            send(MotionEvent.ACTION_UP, 8)
            clock += 1000
        }
        swipe(-300f)
        assertEquals(1, session.progress.page)
        await { page.zoom(4f); page.percentage == 400 }
        swipe(-300f)
        assertEquals("a swipe inside the sheet pans", 1, session.progress.page)
        repeat(8) { if (session.progress.page == 1) swipe(-500f) }
        assertEquals(2, session.progress.page)
    }

    @Test fun bookmarksToggleListJumpAndRemove() {
        tap("书签")
        tap("收藏第 3 页")
        assertEquals(setOf(2), session.progress.bookmarks)
        reader.goTo(0)
        tap("书签")
        tap("收藏第 1 页")
        assertEquals(setOf(0, 2), session.progress.bookmarks)
        layout()
        val list = reader.descendants.filterIsInstance<ListView>().single()
        assertEquals(2, list.count)
        list.performItemClick(list.getChildAt(1), 1, 1)
        assertEquals(2, session.progress.page)
        tap("展开侧栏")
        assertTrue(text("取消收藏第 3 页") != null)
        tap("移除书签")
        assertEquals(setOf(2), session.progress.bookmarks)
        tap("取消收藏第 3 页")
        assertTrue(session.progress.bookmarks.isEmpty())
    }

    @Test fun collapsingReturnsTheWidthAndExpandingRestoresTheDraft() {
        val page = reader.descendants.filterIsInstance<StudyPageView>().single()
        layout()
        val full = page.width
        tap("笔记")
        assertTrue(page.width < full)
        reader.descendants.filterIsInstance<EditText>().single().setText("还没写完")
        tap("收起侧栏")
        assertEquals(full, page.width)
        assertTrue(reader.descendants.none { it is EditText })
        assertTrue(reader.handleKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
        assertEquals(1, session.progress.page)
        tap("展开侧栏")
        assertEquals("还没写完", reader.descendants.filterIsInstance<EditText>().single().text.toString())
        assertTrue(text("展开侧栏") == null)
        tap("关闭")
        assertEquals(full, page.width)
        assertTrue(text("展开侧栏") == null)
    }

    private val noteEditor get() = reader.descendants.filterIsInstance<EditText>().single()

    @Test fun noteDraftSurvivesBothReopenButtonsAndCloseUntilCleared() {
        val draft = "  QA-Draft-1228\n第二行  "
        tap("笔记")
        noteEditor.setText(draft)
        noteEditor.setSelection(5)
        for (entry in listOf("展开侧栏", "笔记")) {
            tap("收起侧栏")
            tap(entry)
            assertEquals(draft, noteEditor.text.toString())
            assertEquals(5, noteEditor.selectionStart)
        }
        tap("关闭")
        tap("笔记")
        assertEquals(draft, noteEditor.text.toString())
        noteEditor.text.clear()
        assertTrue(reader.onBack())
        tap("笔记")
        assertTrue(noteEditor.text.isEmpty())
        assertTrue(session.progress.notes.isEmpty())
    }

    @Test fun noteDraftStaysWithItsSourceThroughTabChangesAndExcerptUntilSaved() {
        tap("笔记")
        noteEditor.setText("全页草稿")
        tap("关闭")
        selectCenter()
        tap("笔记")
        assertTrue(noteEditor.text.isEmpty())
        noteEditor.setText("选区草稿")
        tap("伴读")
        tap("笔记")
        assertEquals("选区草稿", noteEditor.text.toString())
        tap("摘录")
        await { session.progress.notes.size == 1 }
        assertEquals("选区草稿", noteEditor.text.toString())
        tap("保存笔记")
        await { session.progress.notes.size == 2 }
        assertEquals("选区草稿", session.progress.notes.last().text)
        assertEquals(Region(0.25f, 0.25f, 0.75f, 0.75f), session.progress.notes.last().pin?.region)
        tap("关闭")
        tap("笔记")
        assertTrue(noteEditor.text.isEmpty())
        tap("关闭")
        tap("清除选区")
        tap("笔记")
        assertEquals("全页草稿", noteEditor.text.toString())
    }

    @Test fun savingANoteKeepsEditsMadeBeforeTheSaveCompletes() {
        tap("笔记")
        noteEditor.setText("提交这一段")
        tap("保存笔记")
        noteEditor.setText("继续写下一段")
        tap("收起侧栏")
        await { session.progress.notes.size == 1 }
        assertEquals("提交这一段", session.progress.notes.single().text)
        assertTrue(text("展开侧栏") != null)
        tap("笔记")
        assertEquals("继续写下一段", noteEditor.text.toString())
    }

    @Test fun toolbarResumesTheOriginalNoteAfterPagingAndSavingWhileClosedClearsIt() {
        tap("笔记")
        noteEditor.setText("第 3 页的想法")
        reader.goTo(1)
        tap("笔记")
        assertEquals("第 3 页的想法", noteEditor.text.toString())
        tap("保存笔记")
        tap("关闭")
        await { session.progress.notes.size == 1 }
        assertEquals(2, session.progress.notes.single().page)
        assertTrue(reader.descendants.none { it is EditText })
        reader.goTo(2)
        tap("笔记")
        assertTrue(noteEditor.text.isEmpty())
    }

    @Test fun lightExportAndClipboardCarryNoPictures() {
        tap("笔记")
        tap("摘录")
        await { session.progress.notes.size == 1 }
        tap("导出纯文字")
        await { session.markdown.isNotEmpty() }
        val light = session.markdown
        assertEquals("示例-研读笔记-纯文字.md", session.exported)
        assertTrue(light.contains("## 第 3 页 [P.3]") && light.contains("> 正文片段 2"))
        assertFalse(light.contains("base64"))
        tap("复制纯文字")
        val clipboard = reader.context.getSystemService(ClipboardManager::class.java)
        await { clipboard.hasPrimaryClip() }
        assertEquals(light, clipboard.primaryClip!!.getItemAt(0).text.toString())
        tap("导出 Markdown · 1 条")
        await { session.markdown != light }
        assertEquals("示例-研读笔记.md", session.exported)
        assertTrue(session.markdown.length > light.length + 1000)
    }

    @Test fun pageWithoutTextFallsBackToThePictureAndSaysSo() {
        PageProcessor.scanned = true
        selectCenter()
        tap("笔记")
        tap("摘录")
        await { session.progress.notes.size == 1 }
        val note = session.progress.notes.single()
        assertEquals(IMAGE_EXCERPT, note.text)
        assertTrue(File(session.directory, note.pin!!.image).length() > 0)
        assertEquals("未提取到文字，已保存为图像摘录", session.lastMessage)
        tap("检索")
        reader.descendants.filterIsInstance<EditText>().single().setText("正文")
        tap("查找")
        await { text("没有可检索的文字，这可能是扫描文档") != null }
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
        var exported = ""
        var bookmarked: () -> Unit = {}
        var prompt = ""
        var firstPixel = 0

        override fun report(page: Int, total: Int, comic: ComicView?) {
            progress = progress.copy(page = page, total = total)
        }

        override fun toggleBookmark(page: Int) {
            progress = progress.withBookmark(page)
            bookmarked()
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
            exported = name
            this.markdown = markdown
        }

        override fun close() = Unit
        override fun message(text: String) { lastMessage = text }
        override fun toggleChrome() = Unit
    }
}
