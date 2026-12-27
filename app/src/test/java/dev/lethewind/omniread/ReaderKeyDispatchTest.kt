package dev.lethewind.omniread

import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.GridView
import android.widget.TextView
import androidx.core.view.descendants
import dev.lethewind.omniread.comic.ComicSurface
import dev.lethewind.omniread.study.StudyPageView
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    qualifiers = "zh-rCN-w1360dp-h860dp-land-mdpi",
    shadows = [SamplePdfShadow::class, SamplePageShadow::class]
)
abstract class ReaderKeyDispatchTest {
    private lateinit var activity: MainActivity
    private lateinit var desk: ReadingDesk
    private lateinit var book: Book
    private val reader get() = desk.descendants.filterIsInstance<Reader>().single()
    private val comic get() = reader.descendants.filterIsInstance<ComicSurface>().single()
    private val page get() = ReadingStore.shared(activity).state.reading(book.id).page + 1
    private val decor get() = activity.window.decorView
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

    private fun withReader(kind: Kind, check: () -> Unit) {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            activity = controller.get()
            controller.windowFocusChanged(true)
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            await("reading desk") { content.descendants.any { it is ReadingDesk } }
            desk = content.descendants.filterIsInstance<ReadingDesk>().single()
            val grid = desk.descendants.filterIsInstance<GridView>().first()
            await("samples") { grid.childCount == 2 }
            val index = (0 until grid.count).first { (grid.adapter.getItem(it) as Book).kind == kind }
            book = grid.adapter.getItem(index) as Book
            assertTrue(grid.performItemClick(grid.getChildAt(index), index, index.toLong()))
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

    private fun touch(target: View, localX: Float = target.width / 2f, localY: Float = target.height * .9f) {
        val location = IntArray(2)
        target.getLocationInWindow(location)
        val start = SystemClock.uptimeMillis()
        val x = location[0] + localX
        val y = location[1] + localY
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            activity.window.injectInputEvent(event)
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
        val button = desk.descendants.first {
            it.isShown && (it.contentDescription == name || (it as? TextView)?.text == name)
        }
        assertTrue(button.performClick())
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

    @Test fun paperEditorsReceiveVerticalNavigation() = withReader(Kind.PDF) {
        for (name in listOf("目录", "笔记", "伴读")) {
            click(name)
            await("editor") { reader.descendants.any { it is EditText && it.isShown && it.width > 0 } }
            val editor = reader.descendants.filterIsInstance<EditText>().first { it.isShown }
            assertDeliveredTo(editor, KeyEvent.KEYCODE_DPAD_DOWN)
            assertDeliveredTo(editor, KeyEvent.KEYCODE_DPAD_UP)
            assertTrue(reader.onBack())
        }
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
