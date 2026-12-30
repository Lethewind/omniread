package dev.lethewind.omniread.comic

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Caption
import dev.lethewind.omniread.ComicPages
import dev.lethewind.omniread.Engine
import dev.lethewind.omniread.Inference
import dev.lethewind.omniread.Kind
import dev.lethewind.omniread.Note
import dev.lethewind.omniread.Panels
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Progress
import dev.lethewind.omniread.ReaderSession
import dev.lethewind.omniread.Region
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlin.system.measureNanoTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
class ComicReaderTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val main = Looper.getMainLooper()
    private val messages = mutableListOf<String>()
    private val reports = mutableListOf<Int>()
    private var chrome = 0
    private val calls = AtomicInteger()
    private var engineMode = Engine.OFFLINE
    private var blockDecode = false
    private val started = CountDownLatch(1)
    private val resume = CountDownLatch(1)
    private val released = CountDownLatch(1)
    private val closed = AtomicInteger()
    private var repair = false
    private val session = object : ReaderSession {
        override val book = Book("comic", "漫画", Kind.COMIC, File("book"))
        override val directory = File(".")
        override val panels: Panels get() = error("unexpected panel")
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        override var progress = Progress()
        override val spatialCore get() = repair
        override fun setSpatialCore(on: Boolean) { repair = on }
        override val ai = object : Inference {
            override val engine get() = engineMode
            override suspend fun ask(prompt: String, image: Bitmap?): String {
                assertFalse(main.isCurrentThread)
                assertTrue(prompt.contains("中文"))
                assertTrue(image!!.width in 290..310)
                assertTrue(image.height in 270..290)
                calls.incrementAndGet()
                return "测试译文"
            }
        }

        override fun report(page: Int, total: Int, comic: ComicView?) {
            assertTrue(main.isCurrentThread)
            assertEquals(5, total)
            if (progress.total != total || page != progress.page) reports += page
            progress = progress.copy(page = page, total = total, comic = comic)
        }
        override fun toggleChrome() { chrome++ }
        override fun message(text: String) { messages += text }
        override fun updateStudy(pins: List<Pin>, notes: List<Note>) = error("unexpected study")
        override fun toggleBookmark(page: Int) = error("unexpected bookmark")
        override fun updateCaptions(captions: List<Caption>) {
            progress = progress.copy(captions = captions)
        }
        override fun export(name: String, markdown: String) = error("unexpected export")
    }

    private var override: Bitmap? = null
    private val pages = object : ComicPages {
        override val count: Int get() {
            assertFalse(main.isCurrentThread)
            return 5
        }

        override fun size(page: Int): Size {
            assertFalse(main.isCurrentThread)
            return override?.let { Size(it.width, it.height) } ?: if (page == 3) Size(1400, 1000) else Size(1000, 1400)
        }

        override fun decode(page: Int, maxEdge: Int): Bitmap {
            assertFalse(main.isCurrentThread)
            started.countDown()
            if (blockDecode) assertTrue(resume.await(5, TimeUnit.SECONDS))
            assertEquals(0, closed.get())
            override?.let { return checkNotNull(it.copy(Bitmap.Config.ARGB_8888, false)) }
            return if (page == 3) Bitmap.createBitmap(1400, 1000, Bitmap.Config.ARGB_8888) else comicPage()
        }

        override fun close() {
            assertFalse(main.isCurrentThread)
            closed.incrementAndGet()
            released.countDown()
        }
    }
    private val reader by lazy { ComicReader(context, session, pages) }
    private val surface by lazy { reader.children().filterIsInstance<ComicSurface>().single() }

    private fun View.children(): Sequence<View> = sequence {
        yield(this@children)
        if (this@children is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).children())
        }
    }

    private fun click(label: String) {
        val button = reader.children().filterIsInstance<TextView>().single { it.text == label || it.contentDescription == label }
        assertTrue(button.performClick())
    }

    private fun layout() {
        fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
        reader.measure(exact(1400), exact(1000))
        reader.layout(0, 0, 1400, 1000)
    }

    private fun waitUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (!done()) {
            shadowOf(main).idle()
            check(System.nanoTime() < deadline) { "frame timeout, messages=$messages reports=$reports" }
            Thread.sleep(2)
        }
    }

    private fun frameAfter(action: () -> Unit): Frame {
        val before = surface.frame
        action()
        waitUntil { surface.frame != null && surface.frame !== before }
        return checkNotNull(surface.frame)
    }

    private fun touch(start: Point, end: Point = start) {
        val time = SystemClock.uptimeMillis()
        fun dispatch(action: Int, point: Point, delay: Long) {
            val event = MotionEvent.obtain(time, time + delay, action, point.x, point.y, 0)
            surface.dispatchTouchEvent(event)
            event.recycle()
        }
        dispatch(MotionEvent.ACTION_DOWN, start, 0)
        if (end != start) dispatch(MotionEvent.ACTION_MOVE, end, 20)
        dispatch(MotionEvent.ACTION_UP, end, 40)
    }

    @After fun release() {
        resume.countDown()
        session.scope.cancel()
        reader.close()
        assertTrue(released.await(5, TimeUnit.SECONDS))
        assertEquals(1, closed.get())
        assertTrue(messages.toString(), messages.isEmpty())
    }

    @Test fun switchReachesPaintingAndTapDetection() {
        HostSpatialCore.install()
        try {
            override = framedPage()
            val region = Region(240 / 900f, 340 / 1200f, 660 / 900f, 760 / 1200f)
            session.progress = Progress(captions = listOf(Caption(0, region, "", "晚安")))
            fun pixels(frame: Frame) = frame.pages.first().image.let { image ->
                IntArray(image.width * image.height).also { image.getPixels(it, 0, image.width, 0, 0, image.width, image.height) }
            }
            val plain = pixels(frameAfter { layout() })
            click("版式")
            val repaired = pixels(frameAfter { click("精修 关") })
            assertTrue(session.spatialCore)
            assertFalse(plain.contentEquals(repaired))
            assertArrayEquals(plain, pixels(frameAfter { click("精修 开") }))

            session.progress = session.progress.copy(captions = emptyList())
        } finally {
            HostSpatialCore.restore()
        }
    }

    @Test fun refinementFollowsTheFirstFrameAndTheNextPagesArePaintedAhead() {
        HostSpatialCore.install()
        try {
            override = framedPage()
            repair = true
            val region = Region(240 / 900f, 340 / 1200f, 660 / 900f, 760 / 1200f)
            session.progress = Progress(captions = List(3) { Caption(it, region, "", "晚安") })
            assertTrue("the first frame does not wait", frameAfter { layout() }.rough)
            // Warming starts after a pause, which only passes when the clock advances.
            fun elapse() = shadowOf(main).idleFor(20, TimeUnit.MILLISECONDS)
            waitUntil { elapse(); surface.frame?.rough == false }
            val warming = ComicReader::class.java.getDeclaredField("warming").apply { isAccessible = true }
            waitUntil { elapse(); (warming.get(reader) as kotlinx.coroutines.Job).isCompleted }
            val next = frameAfter { click("下一页") }
            assertEquals(setOf(1, 2), next.pages.map { it.slot.page }.toSet())
            assertFalse("painted ahead", next.rough)
        } finally {
            HostSpatialCore.restore()
        }
    }

    @Test fun switchedOnEditTapSelectsTheKernelBox() {
        HostSpatialCore.install()
        try {
            override = framedPage()
            repair = true
            val tap = Point(.5f, .46f)
            val probe = ComicImages(pages, false) { error("not a sample") }
            val (kotlin, native) = runBlocking(Dispatchers.IO) { probe.detect(0, tap, false) to probe.detect(0, tap, true) }
            assertNotEquals(kotlin, native)
            val frame = frameAfter { layout() }
            click("译气泡")
            val shown = frame.pages.first()
            touch(surface.frame!!.pages.first().slot.project(tap.x, tap.y))
            waitUntil { surface.selection != null }
            assertEquals(0, shown.slot.page)
            assertEquals(native, surface.selection!!.box)
            waitUntil { messages.isNotEmpty() }
            messages.clear()
        } finally {
            HostSpatialCore.restore()
        }
    }

    @Test fun realViewHandlesTapsKeysDirectionModeChangesAndStripDrag() {
        val cover = frameAfter { layout() }
        assertEquals(listOf(0), cover.pages.map { it.slot.page })
        touch(Point(700f, 480f))
        assertEquals(1, chrome)
        val rtl = frameAfter { touch(Point(60f, 400f)) }
        assertEquals(listOf(2, 1), rtl.pages.map { it.slot.page })
        click("版式")
        val ltr = frameAfter { click("右起") }
        assertEquals(listOf(1, 2), ltr.pages.map { it.slot.page })
        val wide = frameAfter {
            assertTrue(reader.handleKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
            assertTrue(reader.handleKey(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT)))
        }
        assertEquals(listOf(3), wide.pages.map { it.slot.page })
        assertEquals(2, frameAfter { reader.goTo(2) }.position.page)
        assertEquals(listOf(2), frameAfter { click("单页") }.pages.map { it.slot.page })
        frameAfter { click("条漫") }
        assertTrue(reader.onBack())
        assertFalse(reader.onBack())
        val scrolled = frameAfter { touch(Point(550f, 600f), Point(550f, 200f)) }
        assertTrue(scrolled.position.fraction > 0)
        assertEquals(listOf(0, 1, 3, 2), reports)
        assertFalse(reader.handleKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
    }

    @Test fun sampleTapToPaintAndCachedOriginalSwitchOnOneThousandByFourteenHundred() {
        val initial = frameAfter { layout() }
        surface.frame = initial.copy(script = sampleScript(true) { SAMPLE })
        val page = initial.pages.single()
        val hit = page.slot.project(.25f, .2f)
        val probe = page.slot.project(.25f, .145f)
        val target = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(target)
        fun pixel(): Int {
            surface.draw(canvas)
            return target.getPixel(probe.x.roundToInt(), probe.y.roundToInt())
        }
        val before = pixel()
        val cold = measureNanoTime {
            frameAfter { touch(hit) }
            assertNotEquals(before, pixel())
        }
        val translated = surface.frame!!.pages.single().image
        val hot = measureNanoTime {
            val original = frameAfter { touch(hit) }
            assertSame(page.image, original.pages.single().image)
            assertEquals(before, pixel())
            val cached = frameAfter { touch(hit) }
            assertSame(translated, cached.pages.single().image)
            assertNotEquals(before, pixel())
        }
        println("Comic timing 1000x1400 firstTapToDrawMs=${cold / 1_000_000.0} cachedRoundTripMs=${hot / 1_000_000.0}")
        assertTrue("sample tap exceeded 2 seconds", cold < 2_000_000_000L)
        assertEquals(0, calls.get())
    }

    @Test fun tapFindsBrightBalloonTranslatesOnlyTheCropAndAllowsCornerAdjustment() {
        engineMode = Engine.HOMEWIN
        val start = frameAfter { layout() }.pages.single()
        click("译气泡")
        val translated = frameAfter { touch(start.slot.project(.25f, .2f)) }
        val box = checkNotNull(surface.selection).box
        assertEquals(.1f, box.left, .004f)
        assertEquals(.3f, box.bottom, .004f)
        assertNotEquals(start.image, translated.pages.single().image)
        assertEquals(1, calls.get())
        frameAfter { click("联网翻译") }
        assertEquals(1, calls.get())
        frameAfter {
            touch(start.slot.project(box.right, box.bottom), start.slot.project(.48f, .4f))
        }
        assertEquals(.48f, surface.selection!!.box.right, .001f)
        assertEquals(.4f, surface.selection!!.box.bottom, .001f)
        assertEquals(surface.selection!!.box, session.progress.captions.single().region)
        assertEquals("测试译文", session.progress.captions.single().translation)
        frameAfter { click("横排") }
        val original = frameAfter { click("看原图") }
        assertSame(start.image, original.pages.single().image)
        assertTrue(reader.onBack())
        assertFalse(reader.onBack())
    }

    @Test fun moreThan160AutomaticTranslationsPreserveUserWork() {
        val manual = Caption(1, sampleBox, "", "自己写的译文")
        val recent = List(160) { Caption(it + 2, sampleBox, "", "自动译文 $it", manual = false) }
        session.progress = Progress(captions = listOf(manual) + recent)
        val frame = frameAfter { layout() }
        surface.frame = frame.copy(script = sampleScript(true) { SAMPLE })
        frameAfter { touch(frame.pages.single().slot.project(.25f, .2f)) }
        val saved = session.progress.captions
        assertEquals(161, saved.size)
        assertEquals(manual, saved.first())
        assertFalse(saved.contains(recent.first()))
        assertEquals("谢谢你！", saved.last().translation)
    }

    @Test fun rapidTurnsDuringDecodeAndResizeAreAppliedExactlyOnce() {
        blockDecode = true
        layout()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        click("下一页")
        click("下一页")
        reader.layout(0, 0, 1450, 1000)
        resume.countDown()
        waitUntil { surface.frame?.position?.page == 3 }
        assertEquals(listOf(0, 3), reports)
    }

    @Test fun cancellationDoesNotClosePagesUnderAnActiveDecodeOrWaitOnMain() {
        blockDecode = true
        layout()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        session.scope.cancel()
        reader.close()
        reader.close()
        assertEquals(0, closed.get())
        resume.countDown()
        assertTrue(released.await(5, TimeUnit.SECONDS))
        shadowOf(main).idle()
        assertTrue(reports.isEmpty())
    }

    @Test fun tiltPausesWhileEditingOnLifecyclePauseAndWhenDetached() {
        val manager = shadowOf(context.getSystemService(SensorManager::class.java)!!)
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_GRAVITY))
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        reader.setViewTreeLifecycleOwner(owner)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setContentView(reader)
        controller.windowFocusChanged(true)
        val baseline = manager.listeners.size
        click("版式")
        click("偏头 关")
        assertEquals(baseline + 1, manager.listeners.size)
        click("译气泡")
        assertEquals(baseline, manager.listeners.size)
        click("完成")
        assertEquals(baseline + 1, manager.listeners.size)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(baseline, manager.listeners.size)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        assertEquals(baseline + 1, manager.listeners.size)
        controller.windowFocusChanged(false)
        assertEquals(baseline, manager.listeners.size)
        controller.windowFocusChanged(true)
        assertEquals(baseline + 1, manager.listeners.size)
        activity.setContentView(View(activity))
        assertEquals(baseline, manager.listeners.size)
        controller.pause().stop().destroy()
    }

    @Test fun sensorRegistrationIsIdempotentAndDisableAndStopUnregister() {
        val sensors = context.getSystemService(SensorManager::class.java)!!
        val manager = shadowOf(sensors)
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_GRAVITY))
        val head = HeadTurn(context) {}
        assertTrue(head.listen(15))
        assertTrue(manager.hasListener(head))
        assertTrue(head.listen(15))
        assertTrue(head.listen(0))
        assertFalse(manager.hasListener(head))
        assertTrue(head.listen(20))
        head.stop()
        assertFalse(manager.hasListener(head))
    }
}
