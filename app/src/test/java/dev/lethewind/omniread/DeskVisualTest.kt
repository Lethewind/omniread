package dev.lethewind.omniread

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import dev.lethewind.omniread.comic.HostSpatialCore
import dev.lethewind.omniread.comic.SpatialCore
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import dev.lethewind.omniread.comic.Bend
import dev.lethewind.omniread.comic.ComicSurface
import dev.lethewind.omniread.comic.LeanGauge
import dev.lethewind.omniread.comic.PagePainter
import dev.lethewind.omniread.comic.Patch
import dev.lethewind.omniread.comic.luminance
import dev.lethewind.omniread.comic.pixels
import dev.lethewind.omniread.study.StudyPageView
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.Base64
import java.util.zip.ZipFile
import kotlin.math.roundToInt
import kotlin.system.measureNanoTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35], application = Application::class,
    qualifiers = "zh-rCN-w1360dp-h860dp-land-mdpi",
    shadows = [SamplePdfShadow::class, SamplePageShadow::class]
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeskVisualTest {
    private lateinit var desk: ReadingDesk
    private val grid get() = desk.descendants.filterIsInstance<GridView>().first()
    private val reader get() = desk.descendants.filterIsInstance<Reader>().first()
    private val state get() = ReadingStore.shared(desk.context).state
    private val comic get() = reader.descendants.filterIsInstance<ComicSurface>().single()
    private val artifacts get() = File(checkNotNull(System.getProperty("omniread.visualDir")))

    private fun withDesk(check: () -> Unit) {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.setTheme(R.style.Theme_OmniRead)
            desk = ReadingDesk(activity)
            activity.setContentView(desk)
            controller.windowFocusChanged(true)
            await("book covers") {
                desk.descendants.filterIsInstance<GridView>().any { it.count == 2 && it.childCount == 2 } &&
                    grid.descendants.filterIsInstance<ImageView>().count { it.drawable != null } == 2
            }
            check()
        }
    }

    private fun await(reason: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 12_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            if (condition()) return
            Thread.sleep(12)
        } while (System.nanoTime() < end)
        error("Timed out waiting for $reason")
    }

    private fun click(text: String) {
        fun find() = desk.descendants
            .filter { it.isShown && ((it as? TextView)?.text?.toString() == text || it.contentDescription == text) }
            .firstNotNullOfOrNull { match ->
                generateSequence(match) { it.parent as? View }.takeWhile { it !== desk }.firstOrNull { it.isClickable }
            }
        // Reading controls retire on their own. A tap in the middle of the page brings them back.
        if (find() == null && desk.descendants.any { it is ComicSurface }) {
            gesture(comic, comic.width / 2f, comic.height * .9f)
            settle()
        }
        val button = checkNotNull(find()) { "找不到 $text" }
        assertTrue(button.performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))

    private fun gesture(target: View, x: Float, y: Float, endX: Float = x, endY: Float = y) {
        val origin = Rect()
        desk.offsetDescendantRectToMyCoords(target, origin)
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, dx: Float, dy: Float, time: Long) {
            val event = MotionEvent.obtain(start, start + time, action, origin.left + dx, origin.top + dy, 0)
            try {
                assertTrue(desk.dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, x, y, 0L)
        if (x != endX || y != endY) send(MotionEvent.ACTION_MOVE, endX, endY, 40L)
        send(MotionEvent.ACTION_UP, endX, endY, 60L)
    }

    private fun open(kind: Kind): Book {
        val index = (0 until grid.count).first { (grid.adapter.getItem(it) as Book).kind == kind }
        val book = grid.adapter.getItem(index) as Book
        assertTrue(grid.performItemClick(grid.getChildAt(index), index, index.toLong()))
        await("open $kind") {
            desk.descendants.any { it is Reader && it.width > 0 && it.height > 0 } &&
                state.reading(book.id).total > 0 && when (kind) {
                    Kind.COMIC -> comic.frame != null
                    Kind.PDF -> reader.descendants.filterIsInstance<StudyPageView>().any { it.width > 0 && it.contentDescription != null }
                }
        }
        return book
    }

    private fun capture(name: String, minLightSamples: Int = 100, save: Boolean = true) {
        settle()
        await("images for $name") {
            desk.descendants.filterIsInstance<ImageView>().all { !it.isShown || it.drawable != null || it.width == 0 }
        }
        settle()
        val bitmap = Bitmap.createBitmap(desk.width, desk.height, Bitmap.Config.ARGB_8888)
        await("visible page $name") {
            bitmap.eraseColor(Color.TRANSPARENT)
            desk.draw(Canvas(bitmap))
            var light = 0
            for (x in 0 until desk.width step 8) {
                for (y in 80 until desk.height - 100 step 8) {
                    val color = bitmap.getPixel(x, y)
                    if (Color.red(color) > 188 && Color.green(color) > 188 && Color.blue(color) > 188) light++
                }
            }
            light >= minLightSamples
        }
        if (save) {
            artifacts.mkdirs()
            File(artifacts, "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        bitmap.recycle()
    }

    private fun pressPageKey(code: Int) {
        assertTrue(desk.interceptPageKey(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0)))
        assertTrue(desk.interceptPageKey(KeyEvent(0, 50, KeyEvent.ACTION_DOWN, code, 1)))
        assertTrue(desk.interceptPageKey(KeyEvent(0, 80, KeyEvent.ACTION_UP, code, 0)))
    }

    @Test fun volumeKeysTurnOncePerPressInReadingOrderAndRespectLayout() = withDesk {
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)
        assertFalse(desk.interceptPageKey(down))
        val book = open(Kind.COMIC)
        pressPageKey(KeyEvent.KEYCODE_VOLUME_DOWN)
        await("first spread") { state.reading(book.id).page == 1 }
        assertEquals(listOf(2, 1), comic.frame!!.pages.map { it.slot.page })
        pressPageKey(KeyEvent.KEYCODE_VOLUME_DOWN)
        await("next spread") { state.reading(book.id).page == 3 }
        pressPageKey(KeyEvent.KEYCODE_VOLUME_UP)
        await("previous spread") { state.reading(book.id).page == 1 }
        click("版式")
        click("右起")
        await("left-to-right spread") { comic.frame!!.pages.map { it.slot.page } == listOf(1, 2) }
        click("单页")
        await("single page") { comic.frame!!.pages.size == 1 }
        pressPageKey(KeyEvent.KEYCODE_VOLUME_DOWN)
        await("next single page") { state.reading(book.id).page == 2 }
        pressPageKey(KeyEvent.KEYCODE_VOLUME_UP)
        await("previous single page") { state.reading(book.id).page == 1 }
        click("返回书架")
        assertFalse(desk.interceptPageKey(down))
    }

    @Test fun spatialRepairToggleRefusesWithoutLibraryThenPersistsAndRepaints() = withDesk {
        try {
            SpatialCore.loader = { throw UnsatisfiedLinkError("missing") }
            SpatialCore.reset()
            open(Kind.COMIC)
            assertFalse(state.spatialCore)
            click("版式")
            click("精修 关")
            // The library is loaded off the main thread.
            await("refusal") { ShadowToast.getTextOfLatestToast()?.contains("无法使用气泡精修") == true }
            assertFalse(state.spatialCore)
            HostSpatialCore.install()
            click("精修 关")
            await("repair on") { state.spatialCore }
            settle()
            checkControls()
            click("精修 开")
            await("repair off") { !state.spatialCore }
        } finally {
            HostSpatialCore.restore()
        }
    }

    @Test fun browseSamplesBookmarkAndResume() = withDesk {
        capture("01-shelf", 500)
        val book = open(Kind.COMIC)
        assertEquals(5, state.reading(book.id).total)
        capture("02-comic-cover")
        gesture(comic, 12f, comic.height / 2f)
        await("double spread") { state.reading(book.id).page == 1 }
        assertEquals(listOf(2, 1), comic.frame!!.pages.map { it.slot.page })
        capture("03-comic-pair", 500)
        click("加书签")
        assertEquals(setOf(1), state.reading(book.id).bookmarks)
        click("下一页")
        await("second spread") { state.reading(book.id).page == 3 }
        assertEquals(listOf(4, 3), comic.frame!!.pages.map { it.slot.page })
        capture("04-comic-second-pair", 500)
        click("返回书架")
        click("我的书签")
        await("bookmark list") { grid.count == 1 }
        open(Kind.COMIC)
        assertEquals(3, state.reading(book.id).page)
    }

    @Test fun stripScrollWithinOnePageResumesAfterReopening() = withDesk {
        val book = open(Kind.COMIC)
        click("版式")
        click("条漫")
        click("版式")
        await("strip layout") { comic.frame!!.pages.first().slot.bend.stripExtra > 0f }
        gesture(comic, 600f, 550f, 600f, 160f)
        await("strip movement") { comic.frame!!.position.fraction > .1f }
        val position = comic.frame!!.position
        assertEquals(0, position.page)
        assertEquals(position.fraction, state.reading(book.id).comic!!.fraction, .001f)
        click("返回书架")
        open(Kind.COMIC)
        assertEquals(position.page, comic.frame!!.position.page)
        assertEquals(position.fraction, comic.frame!!.position.fraction, .001f)
        assertTrue(comic.frame!!.pages.first().slot.bend.stripExtra > 0f)
    }

    @Test fun actualSampleBubbleIsPaintedAndRestored() = withDesk {
        val book = open(Kind.COMIC)
        val surface = comic
        gesture(surface, 12f, surface.height / 2f)
        await("double spread") { surface.frame?.pages?.size == 2 }
        settle()
        val frame = requireNotNull(surface.frame)
        val page = frame.pages.single { it.slot.page == 1 }
        val other = frame.pages.single { it.slot.page == 2 }
        assertEquals(8, frame.script.size)
        assertTrue(frame.script.keys.none { it.page == 0 })
        val point = page.slot.project(.78f, .21f)
        val target = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(target)
        surface.draw(canvas)
        val original = target.copy(Bitmap.Config.ARGB_8888, false)
        val elapsed = measureNanoTime {
            gesture(surface, point.x, point.y)
            await("translated frame") { surface.frame !== frame }
            surface.draw(canvas)
        }
        println("Bundled comic 1200x1600 tapToDrawMs=${elapsed / 1_000_000.0}")
        assertTrue("Offline bubble took ${elapsed / 1_000_000} ms", elapsed < 500_000_000L)
        assertTrue(surface.frame!!.pages.single { it.slot.page == 2 }.image === other.image)
        val translated = state.reading(book.id).captions.single()
        assertEquals("今晚的图书馆，比平时更安静呢。", translated.translation)
        val box = translated.region
        val start = page.slot.project(box.left, box.top)
        val end = page.slot.project(box.right, box.bottom)
        settle()
        target.eraseColor(Color.TRANSPARENT)
        surface.draw(canvas)
        var changed = 0
        for (y in 0 until surface.height) for (x in 0 until surface.width) {
            if (target.getPixel(x, y) == original.getPixel(x, y)) continue
            // The arc lifts a balloon by a few pixels between its corners.
            assertTrue("$x,$y changed outside the balloon", x.toFloat() in start.x - 2..end.x + 2 && y.toFloat() in start.y - 16..end.y + 16)
            changed++
        }
        assertTrue(changed > 200)
        capture("08-translated")
        click("看原图")
        await("original") { surface.frame!!.pages.single { it.slot.page == 1 }.image === page.image }
        target.eraseColor(Color.TRANSPARENT)
        settle()
        surface.draw(canvas)
        assertTrue(target.sameAs(original))
        click("返回书架")
        open(Kind.COMIC)
        settle()
        target.eraseColor(Color.TRANSPARENT)
        comic.draw(canvas)
        assertTrue(!target.sameAs(original))
        assertEquals(translated, state.reading(book.id).captions.single())
        original.recycle()
        target.recycle()
    }

    /**
     * Every bundled balloon, at page resolution: the Japanese lettering is gone, the outline and
     * the picture around it are untouched, and the paper is still the white of the artwork.
     */
    @Test fun allEightBalloonsAreCleanedWithoutResidueOrFrames() = withDesk {
        open(Kind.COMIC)
        val script = requireNotNull(comic.frame).script
        assertEquals(listOf(1, 1, 2, 2, 3, 3, 4, 4), script.keys.map { it.page })
        val pages = ZipFile(File(desk.context.filesDir, "library/sample-comic-2/book.cbz")).use { zip ->
            (0..4).map { index -> zip.getInputStream(zip.getEntry("%03d.jpg".format(index))).use(BitmapFactory::decodeStream) }
        }
        for ((bubble, speech) in script) {
            val source = pages[bubble.page]
            val box = bubble.box.pixels(source)
            val blank = PagePainter.render(source, Bend(0f, 0f), listOf(Patch(bubble, speech.copy(zh = " "))), false)
            val name = speech.zh
            var outline = 0
            for (y in box.top until box.bottom) for (x in box.left until box.right) {
                val u = (x + .5f - box.exactCenterX()) / (box.width() / 2f)
                val v = (y + .5f - box.exactCenterY()) / (box.height() / 2f)
                val radius = u * u + v * v
                val pixel = blank.getPixel(x, y)
                if (radius < .8f) {
                    val darkest = minOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
                    assertTrue("$name leaves ink $darkest at $x,$y", darkest >= 244)
                } else if (radius in .9f..1f && luminance(pixel) < 120) outline++
                if (radius > 1.06f) assertEquals("$name touches the picture at $x,$y", source.getPixel(x, y), pixel)
            }
            assertTrue("$name lost its outline", outline > 400)
            blank.recycle()
        }
        pages.forEach { it.recycle() }
    }

    @Test fun paperVerticalKeysKeepToolbarFocusAndConsumeBothEdges() = withDesk {
        val book = open(Kind.PDF)
        reader.goTo(1)
        val bookmark = desk.descendants.first { it.contentDescription == "加书签" }
        bookmark.isFocusableInTouchMode = true
        assertTrue(bookmark.requestFocus())
        pressPageKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(2, state.reading(book.id).page)
        assertTrue(bookmark.hasFocus())
        pressPageKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(2, state.reading(book.id).page)
        click("显示")
        pressPageKey(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals(1, state.reading(book.id).page)
        pressPageKey(KeyEvent.KEYCODE_VOLUME_UP)
        assertEquals(0, state.reading(book.id).page)
        pressPageKey(KeyEvent.KEYCODE_VOLUME_DOWN)
        assertEquals(1, state.reading(book.id).page)
    }

    @Test fun searchBookmarksAndNotesPanesFitTheirContent() = withDesk {
        val book = open(Kind.PDF)
        val paper = reader.descendants.filterIsInstance<StudyPageView>().single()
        settle()
        val full = paper.width
        click("检索")
        reader.descendants.filterIsInstance<EditText>().single().setText("reading")
        click("查找")
        await("search hits") { reader.descendants.filterIsInstance<ListView>().any { it.childCount > 0 } }
        settle()
        capture("29-search", 1000)
        click("加书签")
        click("书签")
        settle()
        assertEquals(setOf(0), state.reading(book.id).bookmarks)
        assertTrue(reader.descendants.any { it is TextView && it.text == "取消收藏第 1 页" })
        capture("30-bookmarks", 1000)
        click("移除书签")
        assertTrue(state.reading(book.id).bookmarks.isEmpty())
        click("笔记")
        click("摘录")
        await("excerpt") { state.reading(book.id).notes.size == 1 }
        settle()
        capture("31-notes", 1000)
        click("收起侧栏")
        settle()
        assertEquals(full, paper.width)
        capture("32-collapsed", 1000)
    }

    @Test fun verticalKeysStayWithContentsEditorsAndDrawer() = withDesk {
        val book = open(Kind.PDF)
        reader.goTo(1)
        fun checkNavigation() {
            for (code in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
                assertFalse(desk.interceptPageKey(KeyEvent(KeyEvent.ACTION_DOWN, code)))
                assertEquals(1, state.reading(book.id).page)
            }
        }
        for (panel in listOf("目录", "检索", "伴读", "笔记")) {
            click(panel)
            settle()
            if (panel == "目录") checkNavigation()
            val editor = reader.descendants.filterIsInstance<EditText>().first { it.isShown }
            assertTrue(editor.requestFocus())
            checkNavigation()
            click("关闭")
        }
        click("伴读与翻译设置")
        checkNavigation()
    }

    @Test fun openPaperAndNavigateToAppendix() = withDesk {
        val book = open(Kind.PDF)
        assertEquals(3, state.reading(book.id).total)
        capture("05-paper", 1000)
        click("伴读")
        click("概括")
        await("local summary") {
            reader.descendants.filterIsInstance<TextView>().any { it.text.startsWith("本地摘要") && it.height > 0 }
        }
        capture("09-companion", 1000)
        click("关闭")
        click("目录")
        val list = reader.descendants.filterIsInstance<ListView>().single()
        await("thumbnails") {
            list.childCount == 3 && list.descendants.filterIsInstance<ImageView>().count { it.drawable != null } == 3
        }
        capture("12-contents", 1000)
        assertTrue(list.performItemClick(list.getChildAt(2), 2, 2L))
        await("appendix") { state.reading(book.id).page == 2 }
        capture("06-appendix", 1000)
    }

    @Test fun paperTintsAndZoomRenderOnThePage() = withDesk {
        open(Kind.PDF)
        val page = reader.descendants.filterIsInstance<StudyPageView>().single()
        capture("page background", 1000, save = false)
        val raster = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
        fun paper(): Int {
            page.draw(Canvas(raster))
            return raster.getPixel(page.width / 2, 12)
        }
        assertEquals(Color.WHITE, paper())
        click("显示")
        click("暖纸")
        val warm = paper()
        assertEquals(Color.rgb(245, 239, 226), warm)
        capture("13-warm", 500)
        checkControls()
        click("护眼深色")
        assertTrue(Color.red(paper()) < 40)
        click("放大")
        assertEquals(125, page.percentage)
        capture("14-night", 0)
        click("原色")
        assertEquals(Color.WHITE, paper())
        click("125%")
        assertEquals(100, page.percentage)
        raster.recycle()
    }

    @Test fun cropArchitectureAndRestoreAlongsideAppendix() = withDesk {
        val book = open(Kind.PDF)
        val page = reader.descendants.filterIsInstance<StudyPageView>().single()
        await("ready to select") { page.width > 0 && page.height > 0 && page.contentDescription == "第 1 页" }
        // Touch only after the first render has established the PDF-to-view mapping.
        capture("ready", 1000, save = false)
        click("框选")
        val scale = page.height / 792f
        val left = (page.width - 612 * scale) / 2f
        gesture(page, left + 310 * scale, 242 * scale, left + 570 * scale, 514 * scale)
        val region = requireNotNull(page.region)
        assertEquals(310f / 612f, region.left, .005f)
        assertEquals(514f / 792f, region.bottom, .005f)
        capture("10-selection", 200)
        click("选区撕左")
        await("pinned diagram") { state.reading(book.id).pins.size == 1 }
        assertEquals(region, state.reading(book.id).pins.single().region)
        click("下页")
        click("下页")
        click("返回书架")
        open(Kind.PDF)
        assertEquals(2, state.reading(book.id).page)
        assertEquals(0, state.reading(book.id).pins.single().page)
        await("restored card") {
            desk.descendants.filterIsInstance<ImageView>().any { it.isShown && it.drawable != null && it.width > 0 }
        }
        capture("11-pin-appendix", 1000)
        click("回跳")
        await("return to architecture") { state.reading(book.id).page == 0 && reader.descendants.filterIsInstance<StudyPageView>().single().region == region }
        click("笔记")
        await("note editor") { reader.descendants.any { it is EditText && it.isShown } }
        val note = "架构图将离线资源依次交给解析、排版和空间渲染模块。对照附录 B 的复现流程。"
        reader.descendants.filterIsInstance<EditText>().first { it.isShown }.setText(note)
        click("保存笔记")
        await("note linked to crop") { state.reading(book.id).notes.size == 1 }
        assertEquals(state.reading(book.id).pins.single(), state.reading(book.id).notes.single().pin)
        click("收纳")
        await("dismiss comparison") { state.reading(book.id).pins.isEmpty() }
        await("export available") { reader.descendants.filterIsInstance<TextView>().any { it.text == "导出 Markdown · 1 条" } }
        val markdown = exportNote()
        assertTrue(markdown.contains(book.title))
        assertTrue(markdown.contains(note))
        assertTrue(markdown.contains("第 1 页"))
        assertTrue(markdown.contains(region.left.toString()) && markdown.contains(region.bottom.toString()))
        val bytes = Base64.getDecoder().decode(markdown.substringAfter("data:image/png;base64,").substringBefore(')'))
        val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertTrue(image.height == 2048 && image.width in 1900..1980)
        image.recycle()
        File(artifacts, "architecture.md").writeText(markdown)
    }

    private fun exportNote(): String {
        val activity = checkNotNull(desk.context.hostActivity())
        val output = object : ByteArrayOutputStream() {
            @Volatile var finished = false
            override fun close() {
                super.close()
                finished = true
            }
        }
        val target = Uri.parse("content://example.org/architecture.md")
        shadowOf(activity.contentResolver).registerOutputStream(target, output)
        click("导出 Markdown · 1 条")
        var launched: Intent? = null
        await("system file chooser") {
            launched = shadowOf(activity).nextStartedActivityForResult?.intent
            launched != null
        }
        val intent = requireNotNull(launched)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals("text/markdown", intent.type)
        shadowOf(activity).receiveResult(intent, Activity.RESULT_OK, Intent().setData(target))
        await("written Markdown") { output.finished }
        return output.toString("UTF-8")
    }

    private fun tapBubble(page: Int) {
        val frame = requireNotNull(comic.frame)
        val slot = frame.pages.first { it.slot.page == page }.slot
        for (bubble in frame.script.keys.filter { it.page == page }) {
            val box = bubble.box
            val point = slot.project((box.left + box.right) / 2, (box.top + box.bottom) / 2)
            val captions = state.progress.values.sumOf { it.captions.size }
            val before = comic.frame
            gesture(comic, point.x, point.y)
            await("caption") { state.progress.values.sumOf { it.captions.size } == captions + 1 && comic.frame !== before }
        }
    }

    /** Nothing clickable may be covered by another control or cut by the window. */
    private fun checkControls() {
        val window = Rect(0, 0, desk.width, desk.height)
        val boxes = desk.descendants.filter { it.isShown && it.isClickable && it is TextView && it.width > 0 }.map {
            val place = IntArray(2).also(it::getLocationInWindow)
            Rect(place[0], place[1], place[0] + it.width, place[1] + it.height) to it
        }.toList()
        for ((index, first) in boxes.withIndex()) {
            val text = first.second as TextView
            val name = "${text.text}${text.contentDescription ?: ""}"
            assertTrue("$name ${first.first}", window.contains(first.first))
            val room = text.width - text.compoundPaddingLeft - text.compoundPaddingRight
            val needed = text.layout?.takeIf { it.lineCount > 0 && text !is EditText }?.getLineWidth(0) ?: 0f
            assertTrue("$name is cut", needed <= room + 1)
            assertTrue("$name is too small", minOf(text.width, text.height) >= 36)
            for (other in boxes.drop(index + 1)) {
                assertTrue("$name covers ${(other.second as TextView).text}", !Rect.intersects(first.first, other.first))
            }
        }
    }

    @Test fun spreadLetteringSelectionAndResumeCard() = withDesk {
        open(Kind.COMIC)
        gesture(comic, 12f, comic.height / 2f)
        await("double spread") { comic.frame?.pages?.size == 2 }
        tapBubble(1)
        tapBubble(2)
        capture("12-spread-translated", 500)
        checkControls()
        click("下一页")
        await("second spread") { comic.frame!!.pages.map { it.slot.page } == listOf(4, 3) }
        tapBubble(3)
        tapBubble(4)
        capture("12b-second-spread-translated", 500)
        click("上一页")
        await("first spread") { comic.frame!!.pages.map { it.slot.page } == listOf(2, 1) }
        click("译气泡")
        val slot = comic.frame!!.pages.first { it.slot.page == 1 }.slot
        slot.project(.78f, .21f).let { gesture(comic, it.x, it.y) }
        capture("13-bubble-editing", 500)
        checkControls()
        click("完成")
        // The controls leave on their own after a quiet moment.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(7))
        assertTrue(desk.descendants.none { it.isShown && it.contentDescription == "返回书架" })
        desk.descendants.filterIsInstance<LeanGauge>().single().show(-.75f, true)
        capture("14-comic-immersive", 500)
        desk.descendants.filterIsInstance<LeanGauge>().single().show(0f, true)
        gesture(comic, comic.width / 2f, comic.height * .9f)
        settle()
        click("版式")
        capture("14b-layout-tray", 500)
        checkControls()
        click("条漫")
        click("版式")
        await("strip") { comic.frame!!.pages.first().slot.bend.stripExtra > 0 }
        capture("15-strip", 200)
        click("返回书架")
        capture("16-shelf-resume", 200)
        checkControls()
    }

    @Test fun researchDeskKeepsPanelsBesideThePageAndCollectsNotes() = withDesk {
        open(Kind.PDF)
        val page = reader.descendants.filterIsInstance<StudyPageView>().single()
        capture("ready", 1000, save = false)
        click("框选")
        capture("17-selecting", 1000)
        val scale = page.height / 792f
        val left = (page.width - 612 * scale) / 2f
        gesture(page, left + 310 * scale, 242 * scale, left + 570 * scale, 514 * scale)
        click("选区撕左")
        await("first pin") { state.progress.values.any { it.pins.size == 1 } }
        settle()
        click("下页")
        capture("ready", 500, save = false)
        click("全页撕右")
        await("second pin") { state.progress.values.any { it.pins.size == 2 } }
        click("显示")
        click("暖纸")
        click("显示")
        capture("18-two-pins-sepia", 500)
        checkControls()
        click("笔记")
        click("摘录")
        await("excerpt") { state.progress.values.any { it.notes.size == 1 } }
        settle()
        reader.descendants.filterIsInstance<EditText>().first { it.isShown }.setText("坐标契约与页面尺寸无关，适合直接复用到译文贴片。")
        click("保存笔记")
        await("note") { state.progress.values.any { it.notes.size == 2 } }
        capture("19-notes-with-pins", 500)
        checkControls()
        val sheet = Rect(0, 0, page.width, page.height).also { desk.offsetDescendantRectToMyCoords(page, it) }
        for (card in desk.descendants.filter { it.contentDescription == "拖动移动摘图" }) {
            val box = Rect(0, 0, card.width, card.height).also { desk.offsetDescendantRectToMyCoords(card, it) }
            assertTrue("$box covers $sheet", !Rect.intersects(box, sheet))
        }
        click("关闭")
        click("显示")
        click("护眼深色")
        click("显示")
        capture("20-night", 0)
        click("返回书架")
        click("摘录笔记")
        capture("21-notebook", 100)
        checkControls()
    }

    @Test fun sourcesAndEndpointUseTheDrawer() = withDesk {
        click("局域网书源")
        capture("22-sources-empty", 0)
        click("添加书源")
        capture("23-source-drawer", 0)
        click("取消")
        val store = ReadingStore.shared(desk.context)
        store.update {
            it.copy(sources = listOf(
                Source("客厅漫画库", "http://comics.example.org/shelf/", Protocol.HTTP),
                Source("研究资料", "https://papers.example.org/dav/", Protocol.WEBDAV),
            ))
        }
        click("设置")
        click("OpenAI 兼容视觉模型")
        capture("24-endpoint-drawer", 0)
        val fields = desk.descendants.filterIsInstance<Field>().filter { it.isShown }.toList()
        assertEquals(4, fields.size)
        val keyInput = fields.last().input
        assertFalse(keyInput.isSaveEnabled)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, keyInput.importantForAutofill)
        assertTrue(keyInput.transformationMethod is android.text.method.PasswordTransformationMethod)
        click("保存")
        assertTrue(desk.descendants.filterIsInstance<TextView>().any { it.isShown && it.text.startsWith("填写 HTTP(S)") })
        assertEquals(Engine.OFFLINE, state.endpoint.engine)
        fields[0].input.setText("https://example.org/v1")
        fields[1].input.setText("reader")
        fields[2].input.setText("pictures")
        click("保存")
        settle()
        assertEquals(Endpoint(Engine.OPENAI, "https://example.org/v1", "reader", "pictures"), state.endpoint)
        click("设置，当前引擎：OpenAI 兼容视觉模型")
        click("离线词典与摘要")
        click("保存")
        settle()
        capture("25-sources", 0)
        checkControls()
    }

    @Test @Config(qualifiers = "zh-rCN-w800dp-h540dp-land-mdpi")
    fun compactReadersKeepTheirControls() = withDesk {
        open(Kind.COMIC)
        gesture(comic, 12f, comic.height / 2f)
        await("double spread") { comic.frame?.pages?.size == 2 }
        tapBubble(1)
        capture("26-compact-comic", 50)
        checkControls()
        click("返回书架")
        open(Kind.PDF)
        capture("ready", 100, save = false)
        click("全页撕左")
        await("pin") { state.progress.values.any { it.pins.size == 1 } }
        capture("27-compact-paper", 100)
        click("伴读")
        capture("28-compact-companion", 50)
        checkControls()
        assertTrue(desk.descendants.none { it.isShown && it.contentDescription == "拖动移动摘图" })
        click("关闭")
        settle()
        assertTrue(desk.descendants.any { it.isShown && it.contentDescription == "拖动移动摘图" })
        checkControls()
    }

    @Test @Config(qualifiers = "zh-rCN-w800dp-h540dp-land-mdpi")
    fun compactNotesKeepEveryExportReachable() = withDesk {
        open(Kind.PDF)
        capture("ready", 100, save = false)
        click("笔记")
        click("摘录")
        await("excerpt") { state.progress.values.any { it.notes.size == 1 } }
        settle()
        reader.descendants.filterIsInstance<EditText>().first { it.isShown }.setText("矮窗口里的第二条笔记。")
        click("保存笔记")
        await("note") { state.progress.values.any { it.notes.size == 2 } }
        capture("33-compact-notes", 50)
        fun button(text: String) = reader.descendants.filterIsInstance<TextView>().single { it.isShown && it.text == text }
        fun assertOnScreen(text: String) {
            val view = button(text)
            val visible = Rect()
            assertTrue("$text is off the pane", view.getGlobalVisibleRect(visible))
            assertEquals("$text is cut", view.height, visible.height())
        }
        // The exports and the note actions need no scrolling.
        for (text in listOf("导出 Markdown · 2 条", "复制纯文字", "导出纯文字", "保存笔记")) assertOnScreen(text)
        // The archive actions are at most one scroll away.
        val archive = button("导出批注包")
        archive.requestRectangleOnScreen(Rect(0, 0, archive.width, archive.height), true)
        settle()
        assertOnScreen("导出批注包")
        assertOnScreen("导入批注包")
        assertOnScreen("导出 Markdown · 2 条")
        capture("34-compact-notes-scrolled", 50)
        val list = reader.descendants.filterIsInstance<ListView>().single { it.isShown }
        list.requestRectangleOnScreen(Rect(0, 0, list.width, list.height), true)
        settle()
        val shown = Rect()
        assertTrue("saved notes are unreachable", list.getGlobalVisibleRect(shown) && shown.height() >= 80)
        assertOnScreen("导出 Markdown · 2 条")
        capture("35-compact-notes-list", 50)
    }

    @Test @Config(qualifiers = "zh-rCN-w800dp-h540dp-land-mdpi")
    fun compactShelfFiltersBothFormats() = withDesk {
        capture("07-compact", 300)
        assertTrue(grid.getChildAt(0).bottom <= grid.height)
        assertTrue(grid.getChildAt(1).bottom <= grid.height)
        click("漫画")
        await("comic filter") { grid.count == 1 }
        assertEquals(Kind.COMIC, (grid.adapter.getItem(0) as Book).kind)
        click("论文与文档")
        assertEquals(Kind.PDF, (grid.adapter.getItem(0) as Book).kind)
    }

    @Test fun shelfSortsInPlaceAndShowsProgressAndNotes() = withDesk {
        val paper = (0 until grid.count).map { grid.adapter.getItem(it) as Book }.first { it.kind == Kind.PDF }
        ReadingStore.shared(desk.context).changeBook(paper.id) {
            it.copy(page = 0, total = 4, notes = listOf(Note(0, "一"), Note(1, "二")), bookmarks = setOf(1))
        }
        fun order() = (0 until grid.count).map { (grid.adapter.getItem(it) as Book).kind }
        for ((sort, kinds) in listOf(
            "排序：最近阅读" to listOf(Kind.PDF, Kind.COMIC),
            "排序：标题" to listOf(Kind.PDF, Kind.COMIC),
            "排序：格式" to listOf(Kind.PDF, Kind.COMIC),
        )) {
            click(sort)
            assertEquals(sort, kinds, order())
        }
        assertEquals(dev.lethewind.omniread.library.ShelfSort.RECENT, state.shelfSort)
        settle()
        val texts = grid.descendants.filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertTrue("$texts", "PDF · 25% · 第 1 / 4 页" in texts && "2 条批注 · 1 个书签" in texts)
        capture("36-shelf-progress", 300)
        click("论文包")
        await("no packs") { desk.descendants.any { it is TextView && it.isShown && it.text.startsWith("导入 .omnipack") } }
    }

    @Test fun aLostFileIsExplainedAndNotesStayUntilRemoved() = withDesk {
        val book = (0 until grid.count).map { grid.adapter.getItem(it) as Book }.first { it.kind == Kind.COMIC }
        ReadingStore.shared(desk.context).changeBook(book.id) { it.copy(notes = listOf(Note(0, "保留"))) }
        assertTrue(book.file.delete())
        val index = (0 until grid.count).first { (grid.adapter.getItem(it) as Book).id == book.id }
        grid.performItemClick(grid.getChildAt(index), index, index.toLong())
        await("explanation") { desk.descendants.any { it is TextView && it.isShown && it.text == "「${book.title}」文件缺失" } }
        capture("37-lost-file", 0)
        assertEquals("保留", state.reading(book.id).notes.single().text)
        click("暂时保留")
        await("marked") { grid.descendants.any { it is TextView && it.text == "漫画 · 文件缺失" } }
        assertEquals(2, grid.count)
    }
}
