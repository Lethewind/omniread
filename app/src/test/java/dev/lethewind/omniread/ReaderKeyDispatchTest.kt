package dev.lethewind.omniread

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.GridView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import dev.lethewind.omniread.comic.ComicSurface
import dev.lethewind.omniread.library.BookLibrary
import dev.lethewind.omniread.study.StudyPageView
import java.io.File
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowViewRootImpl

// Observe the boundary where PhoneWindow hands an unconsumed volume key to the media service.
@Implements(MediaSessionManager::class)
class VolumeDispatchShadow {
    val actions = mutableListOf<Int>()

    @Implementation fun __constructor__(context: Context) = Unit

    @Implementation
    fun dispatchVolumeKeyEventAsSystemService(event: KeyEvent, streamType: Int) {
        actions.add(event.action)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    qualifiers = "zh-rCN-w1360dp-h860dp-land-mdpi",
    shadows = [SamplePdfShadow::class, SamplePageShadow::class]
)
abstract class ReaderKeyDispatchTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var activity: MainActivity
    private lateinit var desk: ReadingDesk
    private lateinit var book: Book
    private val reader get() = desk.descendants.filterIsInstance<Reader>().single()
    private val comic get() = reader.descendants.filterIsInstance<ComicSurface>().single()
    private val page get() = ReadingStore.shared(desk.context).state.reading(book.id).page + 1
    private val decor get() = desk.rootView
    private val mainLoop get() = shadowOf(Looper.getMainLooper())

    private fun await(reason: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 12_000_000_000L
        do {
            mainLoop.idleFor(Duration.ofMillis(30))
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        error("Timed out waiting for $reason")
    }

    private fun withReader(kind: Kind, importFile: File? = null, check: () -> Unit) {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            activity = controller.get()
            controller.windowFocusChanged(true)
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            await("reading desk") { content.descendants.any { it is ReadingDesk } }
            desk = content.descendants.filterIsInstance<ReadingDesk>().single()
            val grid = desk.descendants.filterIsInstance<GridView>().first()
            await("samples") { grid.childCount == 2 }
            if (importFile == null) {
                val index = (0 until grid.count).first { (grid.adapter.getItem(it) as Book).kind == kind }
                book = grid.adapter.getItem(index) as Book
                assertTrue(grid.performItemClick(grid.getChildAt(index), index, index.toLong()))
            } else {
                controller.newIntent(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.fromFile(importFile), "application/pdf"))
                await("imported paper") { grid.count == 3 }
                book = (0 until grid.count).map { grid.adapter.getItem(it) as Book }.single { !it.sample }
                assertEquals(kind, book.kind)
                assertTrue(importFile.readBytes().contentEquals(book.file.readBytes()))
            }
            await("open $kind") { ReadingStore.shared(activity).state.reading(book.id).total > 0 }
            reader.goTo(1)
            await("second page") { page == 2 }
            check()
        }
    }

    private fun press(code: Int, expected: Int) {
        val start = SystemClock.uptimeMillis()
        assertTrue("down $code", activity.dispatchKeyEvent(KeyEvent(start, start, KeyEvent.ACTION_DOWN, code, 0)))
        if (book.kind == Kind.PDF) assertEquals(expected, page)
        else await("spread $expected on down") { page == expected }
        assertTrue(activity.dispatchKeyEvent(KeyEvent(start, start + 50, KeyEvent.ACTION_DOWN, code, 1)))
        assertTrue(activity.dispatchKeyEvent(KeyEvent(start, start + 80, KeyEvent.ACTION_UP, code, 0)))
        mainLoop.idleFor(Duration.ofMillis(100))
        assertEquals(expected, page)
    }

    private fun touch(
        target: View, localX: Float = target.width / 2f, localY: Float = target.height * .9f,
        window: Window = activity.window,
    ) {
        val location = IntArray(2)
        target.getLocationInWindow(location)
        val start = SystemClock.uptimeMillis()
        val x = location[0] + localX
        val y = location[1] + localY
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            window.injectInputEvent(event)
            mainLoop.idleFor(Duration.ofMillis(30))
        }
        mainLoop.idleFor(Duration.ofMillis(500))
        assertTrue("in touch mode", desk.isInTouchMode)
    }

    private fun touchWithoutFocus(target: View) {
        touch(target)
        decor.findFocus()?.clearFocus()
        assertNull(decor.findFocus())
    }

    private fun click(name: String) {
        val match = desk.descendants.first {
            it.isShown && (it.contentDescription == name || (it as? TextView)?.text == name)
        }
        val button = generateSequence(match) { it.parent as? View }.first { it.isClickable }
        assertTrue(button.performClick())
    }

    protected open fun setWindowContent(window: Window, host: ComponentActivity, desk: ReadingDesk) {
        window.setContentView(desk)
    }

    // A second DecorView shares the activity context, but its callback skips activity dispatch
    // and can let PhoneWindow handle volume before any unhandled-key listener runs.
    private fun withIndependentPaper(check: (Window, StudyPageView, Dialog) -> Unit) {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val host = controller.get()
            val hostCallback = host.window.callback
            val dialog = object : Dialog(host, android.R.style.Theme_Material_NoActionBar) {
                override fun dispatchKeyEvent(event: KeyEvent) = false
            }
            val window = requireNotNull(dialog.window)
            desk = ReadingDesk(dialog.context)
            setWindowContent(window, host, desk)
            dialog.show()
            try {
                await("independent window") { desk.isLaidOut }
                assertSame(window.decorView, decor)
                assertSame(hostCallback, host.window.callback)
                // Robolectric only gives the activity window focus automatically.
                Shadow.extract<ShadowViewRootImpl>(decor.parent).callWindowFocusChanged(true)
                await("window input focus") { decor.hasWindowFocus() }
                val grid = desk.descendants.filterIsInstance<GridView>().first()
                await("samples") { grid.childCount == 2 }
                val index = (0 until grid.count).first { (grid.adapter.getItem(it) as Book).kind == Kind.PDF }
                book = grid.adapter.getItem(index) as Book
                touch(grid.getChildAt(index), window = window)
                await("open PDF by touch") { ReadingStore.shared(host).state.reading(book.id).total == 3 }
                reader.goTo(1)
                assertEquals(2, page)
                check(window, reader.descendants.filterIsInstance<StudyPageView>().single(), dialog)
            } finally {
                dialog.dismiss()
                mainLoop.idle()
            }
        }
    }

    private fun forEachUnfocusedVolumeKey(
        window: Window, paper: StudyPageView, turn: (code: Int, expected: Int, scenario: String) -> Unit,
    ) {
        val toolbar = reader.descendants.filterIsInstance<Ornament>().single()
        val bar = desk.descendants.filterIsInstance<ReadingBar>().single()
        for (expanded in listOf(true, false)) {
            if (toolbar.isShown != expanded) touch(paper, window = window)
            for (zoom in listOf(100, 125)) {
                for ((code, expected) in listOf(KeyEvent.KEYCODE_VOLUME_DOWN to 3, KeyEvent.KEYCODE_VOLUME_UP to 2)) {
                    if (zoom == 100) paper.resetZoom() else await("zoom") {
                        if (paper.percentage != zoom) paper.zoom(1.25f)
                        paper.percentage == zoom
                    }
                    assertEquals(zoom, paper.percentage)
                    assertEquals(expanded, toolbar.isShown)
                    assertEquals(expanded, bar.isShown)
                    decor.findFocus()?.clearFocus()
                    assertTrue(decor.hasWindowFocus())
                    assertTrue(desk.isInTouchMode)
                    assertNull(decor.findFocus())
                    turn(code, expected, "$zoom% expanded=$expanded key=$code")
                }
            }
        }
    }

    @Test fun independentWindowKeepsVolumeKeysWithZeroFocus() = withIndependentPaper { window, paper, original ->
        val failures = mutableListOf<String>()
        forEachUnfocusedVolumeKey(window, paper) { code, expected, scenario ->
            val time = SystemClock.uptimeMillis()
            val events = listOf(
                KeyEvent(time, time, KeyEvent.ACTION_DOWN, code, 0),
                KeyEvent(time, time + 50, KeyEvent.ACTION_DOWN, code, 1),
                KeyEvent(time, time + 80, KeyEvent.ACTION_UP, code, 0),
            )
            for (event in events) {
                val consumed = window.callback.dispatchKeyEvent(event)
                if (!consumed || page != expected || paper.page != expected - 1) {
                    failures += "$scenario action=${event.action} repeat=${event.repeatCount} " +
                        "consumed=$consumed page=$page expected=$expected"
                }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
        window.setContentView(View(desk.context))
        assertSame(original, window.callback)
    }

    @Test @Config(shadows = [VolumeDispatchShadow::class])
    fun independentWindowStopsVolumeBeforeMedia() = checkVolumeDispatch(replaceCallback = false)

    @Test @Config(shadows = [VolumeDispatchShadow::class])
    fun independentWindowUsesUnhandledKeysAfterCallbackReplacement() = checkVolumeDispatch(replaceCallback = true)

    private fun checkVolumeDispatch(replaceCallback: Boolean) = withIndependentPaper { window, paper, original ->
        // Skip the desk's wrapper to exercise the unhandled-key walk through ViewRootImpl.
        val replacement = object : Window.Callback by original {
            override fun dispatchKeyEvent(event: KeyEvent) = window.superDispatchKeyEvent(event)
        }
        if (replaceCallback) window.callback = replacement
        val media = Shadow.extract<VolumeDispatchShadow>(window.context.getSystemService(MediaSessionManager::class.java))
        val audio = requireNotNull(desk.context.getSystemService(AudioManager::class.java))
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        val actions = listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)
        fun send(code: Int, action: Int) {
            window.injectInputEvent(KeyEvent(action, code))
            mainLoop.idleFor(Duration.ofMillis(50))
        }
        forEachUnfocusedVolumeKey(window, paper) { code, expected, scenario ->
            for (action in actions) {
                send(code, action)
                assertEquals(scenario, emptyList<Int>(), media.actions)
                assertEquals(scenario, 5, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
                assertEquals(scenario, expected, page)
                assertEquals(scenario, expected - 1, paper.page)
            }
        }
        touch(paper, window = window)
        click("返回书架")
        for (action in actions) send(KeyEvent.KEYCODE_VOLUME_DOWN, action)
        assertEquals("media receives both events on the shelf", actions, media.actions)
        window.setContentView(View(desk.context))
        assertSame(if (replaceCallback) replacement else original, window.callback)
    }

    @Test fun independentWindowFocusFollowsThePaperAndRespectsEditing() = withIndependentPaper { window, paper, _ ->
        assertTrue("PDF focus after touch open", reader.isFocused || paper.isFocused)
        assertTrue(reader.isFocusableInTouchMode && paper.isFocusableInTouchMode)
        decor.findFocus()?.clearFocus()
        touch(paper, window = window)
        assertSame(paper, decor.findFocus())
        for ((code, expected) in listOf(KeyEvent.KEYCODE_VOLUME_DOWN to 3, KeyEvent.KEYCODE_VOLUME_UP to 2)) {
            assertTrue(decor.dispatchKeyEventPreIme(KeyEvent(KeyEvent.ACTION_DOWN, code)))
            assertTrue(decor.dispatchKeyEventPreIme(KeyEvent(KeyEvent.ACTION_UP, code)))
            assertEquals(expected, page)
        }
        touch(paper, window = window)
        click("显示")
        decor.findFocus()?.clearFocus()
        click("显示")
        assertSame(paper, decor.findFocus())
        click("笔记")
        val editor = reader.descendants.filterIsInstance<EditText>().first { it.isShown }
        assertTrue(editor.requestFocus())
        editor.setText("draft")
        paper.performClick()
        assertSame(editor, decor.findFocus())
        paper.performClick()
        assertFalse(window.callback.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)))
        assertEquals(2, page)
        assertSame(editor, decor.findFocus())
        click("收起侧栏")
        assertSame(paper, decor.findFocus())
        click("笔记")
        assertEquals("draft", editor.text.toString())
        assertTrue(editor.requestFocus())
        click("关闭")
        assertSame(paper, decor.findFocus())
        click("伴读与翻译设置")
        click("OpenAI 兼容视觉模型")
        assertTrue(desk.descendants.filterIsInstance<EditText>().first { it.isShown }.requestFocus())
        assertFalse(window.callback.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)))
        click("关闭抽屉")
        assertTrue(reader.isFocused || paper.isFocused)
        val root = Shadow.extract<ShadowViewRootImpl>(decor.parent)
        root.callWindowFocusChanged(false)
        await("window covered") { !decor.hasWindowFocus() }
        decor.findFocus()?.clearFocus()
        root.callWindowFocusChanged(true)
        await("window uncovered") { decor.hasWindowFocus() }
        assertTrue(reader.isFocused || paper.isFocused)
        click("返回书架")
        assertFalse(window.callback.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)))
    }

    @Test fun paperTurnsOnFirstDownAndUpWithoutChildFocus() = withReader(Kind.PDF) {
        val paper = reader.descendants.filterIsInstance<StudyPageView>().single()
        touchWithoutFocus(paper)
        press(KeyEvent.KEYCODE_DPAD_DOWN, 3)
        assertEquals(2, paper.page)
        touchWithoutFocus(paper)
        press(KeyEvent.KEYCODE_DPAD_UP, 2)
        assertEquals(1, paper.page)
    }

    @Test fun paperKeepsTheFirstKeyThroughWindowTouchModeChanges() = withReader(Kind.PDF) {
        val paper = reader.descendants.filterIsInstance<StudyPageView>().single()
        val bar = desk.descendants.filterIsInstance<ReadingBar>().single()
        fun turn(code: Int, expected: Int, expanded: Boolean) {
            touchWithoutFocus(paper)
            assertEquals(expanded, bar.isShown)
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                activity.window.injectInputEvent(KeyEvent(action, code))
                mainLoop.idleFor(Duration.ofMillis(50))
                assertEquals(expected, page)
            }
        }
        turn(KeyEvent.KEYCODE_DPAD_DOWN, 3, false)
        turn(KeyEvent.KEYCODE_DPAD_UP, 2, true)
        touch(paper)
        turn(KeyEvent.KEYCODE_DPAD_DOWN, 3, true)
        turn(KeyEvent.KEYCODE_DPAD_UP, 2, false)
    }

    @Test fun cachedPaperVolumeKeysTurnWithAndWithoutBarsAndZoom() {
        val app = RuntimeEnvironment.getApplication()
        val cached = runBlocking { BookLibrary(app).books().single { it.kind == Kind.PDF } }
        // Simulate an earlier install whose sample differs from the current asset.
        cached.file.appendText("\n% cached edition\n")
        val cachedSize = cached.file.length()
        withReader(Kind.PDF) {
            assertTrue(book.sample)
            assertEquals(cachedSize, book.file.length())
            checkPaperVolumeKeys()
        }
    }

    @Test fun importedPaperVolumeKeysTurnWithAndWithoutBarsAndZoom() {
        val file = folder.newFile("paper.pdf")
        RuntimeEnvironment.getApplication().assets.open("samples/paper.pdf").use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        withReader(Kind.PDF, file) { checkPaperVolumeKeys() }
    }

    private fun checkPaperVolumeKeys() {
        val paper = reader.descendants.filterIsInstance<StudyPageView>().single()
        val toolbar = reader.descendants.filterIsInstance<Ornament>().single()
        val audio = requireNotNull(activity.getSystemService(AudioManager::class.java))
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        fun turn(code: Int, expected: Int, zoom: Int) {
            if (zoom == 125) await("zoom") {
                paper.zoom(1.25f)
                paper.percentage == zoom
            }
            assertEquals(zoom, paper.percentage)
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                activity.window.injectInputEvent(KeyEvent(action, code))
                mainLoop.idleFor(Duration.ofMillis(50))
                assertEquals(expected, page)
                assertEquals(expected - 1, paper.page)
                assertEquals(5, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            }
            assertEquals(100, paper.percentage)
        }
        for (expanded in listOf(true, false)) {
            if (!expanded) touchWithoutFocus(paper)
            assertEquals(expanded, toolbar.isShown)
            for (zoom in listOf(100, 125)) {
                turn(KeyEvent.KEYCODE_VOLUME_DOWN, 3, zoom)
                turn(KeyEvent.KEYCODE_VOLUME_UP, 2, zoom)
            }
        }
    }

    @Test fun paperConsumesVolumeRepeatsAndReleasesEvenAtPageLimits() = withReader(Kind.PDF) {
        val next = KeyEvent.KEYCODE_VOLUME_DOWN
        val previous = KeyEvent.KEYCODE_VOLUME_UP
        assertTrue(desk.dispatchKeyEventPreIme(KeyEvent(KeyEvent.ACTION_DOWN, next)))
        assertTrue(desk.dispatchKeyEventPreIme(KeyEvent(KeyEvent.ACTION_UP, next)))
        assertEquals(3, page)
        press(next, 3)
        assertTrue(activity.onKeyDown(previous, KeyEvent(KeyEvent.ACTION_DOWN, previous)))
        assertTrue(activity.onKeyUp(previous, KeyEvent(KeyEvent.ACTION_UP, previous)))
        assertEquals(2, page)
        press(previous, 1)
        press(previous, 1)
        press(next, 2)
    }

    @Test fun comicVolumeKeysTurnTheSpreadBeforeAnyFocusedView() = withReader(Kind.COMIC) {
        val outside = TextView(activity).apply {
            isFocusableInTouchMode = true
            setOnKeyListener { _, _, _ -> error("Volume key escaped the activity") }
        }
        activity.addContentView(outside, ViewGroup.LayoutParams(1, 1))
        await("outside focus target") { outside.width > 0 }
        assertTrue(outside.requestFocus())
        assertSame(outside, decor.findFocus())
        press(KeyEvent.KEYCODE_VOLUME_DOWN, 4)
        assertEquals(listOf(4, 3), comic.frame!!.pages.map { it.slot.page })
        press(KeyEvent.KEYCODE_VOLUME_UP, 2)
        assertEquals(listOf(2, 1), comic.frame!!.pages.map { it.slot.page })
        press(KeyEvent.KEYCODE_VOLUME_UP, 1)
        press(KeyEvent.KEYCODE_VOLUME_DOWN, 2)
        click("版式")
        click("右起")
        await("left-to-right spread") { comic.frame!!.pages.map { it.slot.page } == listOf(1, 2) }
        press(KeyEvent.KEYCODE_VOLUME_DOWN, 4)
        assertEquals(listOf(3, 4), comic.frame!!.pages.map { it.slot.page })
        press(KeyEvent.KEYCODE_VOLUME_UP, 2)
    }

    @Test fun volumeIsHandledBeforeImeAndByBothActivityCallbacks() = withReader(Kind.COMIC) {
        touch(comic)
        assertTrue("focus in the reader after touch", reader.hasFocus())
        val next = KeyEvent.KEYCODE_VOLUME_DOWN
        val previous = KeyEvent.KEYCODE_VOLUME_UP
        assertTrue(decor.dispatchKeyEventPreIme(KeyEvent(KeyEvent.ACTION_DOWN, next)))
        assertTrue(decor.dispatchKeyEventPreIme(KeyEvent(KeyEvent.ACTION_UP, next)))
        await("next spread") { page == 4 }
        assertTrue(activity.onKeyDown(previous, KeyEvent(KeyEvent.ACTION_DOWN, previous)))
        assertTrue(activity.onKeyUp(previous, KeyEvent(KeyEvent.ACTION_UP, previous)))
        await("previous spread") { page == 2 }
    }

    @Test fun volumeThroughWindowLeavesMusicVolumeAloneWithAndWithoutBars() = withReader(Kind.COMIC) {
        val audio = requireNotNull(activity.getSystemService(AudioManager::class.java))
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        assertEquals(5, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        val bar = desk.descendants.filterIsInstance<ReadingBar>().single()
        for (expanded in listOf(true, false)) {
            if (!expanded) touchWithoutFocus(comic)
            assertEquals(expanded, bar.isShown)
            for ((code, expected) in listOf(KeyEvent.KEYCODE_VOLUME_DOWN to 4, KeyEvent.KEYCODE_VOLUME_UP to 2)) {
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    activity.window.injectInputEvent(KeyEvent(action, code))
                    mainLoop.idleFor(Duration.ofMillis(50))
                    assertEquals(5, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
                }
                await("spread starting at $expected") { page == expected }
            }
        }
    }

    private fun assertDeliveredTo(target: View, code: Int) {
        target.isFocusableInTouchMode = true
        assertTrue(target.requestFocus())
        assertSame(target, decor.findFocus())
        val received = mutableListOf<Int>()
        target.setOnKeyListener { _, _, event -> received.add(event.action) }
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            assertFalse(decor.dispatchKeyEventPreIme(KeyEvent(action, code)))
            assertTrue(activity.dispatchKeyEvent(KeyEvent(action, code)))
        }
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), received)
        assertEquals(2, page)
    }

    @Test fun paperEditorsReceiveVerticalNavigationAndVolumeKeys() = withReader(Kind.PDF) {
        for (name in listOf("目录", "检索", "笔记", "伴读")) {
            click(name)
            await("editor") { reader.descendants.any { it is EditText && it.isShown && it.width > 0 } }
            val editor = reader.descendants.filterIsInstance<EditText>().first { it.isShown }
            assertDeliveredTo(editor, KeyEvent.KEYCODE_DPAD_DOWN)
            assertDeliveredTo(editor, KeyEvent.KEYCODE_DPAD_UP)
            assertDeliveredTo(editor, KeyEvent.KEYCODE_VOLUME_DOWN)
            assertDeliveredTo(editor, KeyEvent.KEYCODE_VOLUME_UP)
            assertTrue(reader.onBack())
        }
        click("返回书架")
        val shelf = desk.descendants.filterIsInstance<GridView>().first()
        assertDeliveredTo(shelf, KeyEvent.KEYCODE_VOLUME_DOWN)
        assertDeliveredTo(shelf, KeyEvent.KEYCODE_VOLUME_UP)
    }

    @Test fun comicVolumeStaysWithEditorsAndSettings() = withReader(Kind.COMIC) {
        click("译气泡")
        val slot = comic.frame!!.pages.single { it.slot.page == 1 }.slot
        val point = slot.project(.78f, .21f)
        touch(comic, point.x, point.y)
        click("输入文字")
        await("bubble editor") { reader.descendants.any { it is EditText && it.width > 0 } }
        val bubble = reader.descendants.filterIsInstance<EditText>().single()
        assertDeliveredTo(bubble, KeyEvent.KEYCODE_VOLUME_DOWN)
        assertDeliveredTo(bubble, KeyEvent.KEYCODE_VOLUME_UP)
        click("取消")
        click("完成")

        // A text field hosted alongside AndroidView also owns its key events.
        val editor = EditText(activity)
        activity.addContentView(editor, ViewGroup.LayoutParams(100, 60))
        await("editor") { editor.width > 0 }
        assertDeliveredTo(editor, KeyEvent.KEYCODE_VOLUME_DOWN)
        assertDeliveredTo(editor, KeyEvent.KEYCODE_VOLUME_UP)
        editor.visibility = View.GONE
        click("伴读与翻译设置")
        val close = desk.descendants.first { it.contentDescription == "关闭抽屉" }
        await("settings") { close.width > 0 }
        assertDeliveredTo(close, KeyEvent.KEYCODE_VOLUME_DOWN)
        assertDeliveredTo(close, KeyEvent.KEYCODE_VOLUME_UP)
    }
}
