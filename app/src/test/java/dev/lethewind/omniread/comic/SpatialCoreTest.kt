package dev.lethewind.omniread.comic

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import dev.lethewind.omniread.ComicPages
import dev.lethewind.omniread.ReadingStore
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.ShelfState
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

private fun Bitmap.argb() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

/** A dotted-tone balloon with a black outline and three strokes of lettering. */
private fun tonedPage(): Bitmap {
    val page = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(page)
    canvas.drawColor(Color.rgb(40, 46, 60))
    val paint = Paint().apply { color = Color.WHITE }
    canvas.drawOval(100f, 150f, 500f, 550f, paint)
    paint.color = Color.rgb(90, 90, 90)
    for (y in 150 until 550 step 8) for (x in 100 until 500 step 8) {
        val dx = (x - 300) / 190f
        val dy = (y - 350) / 190f
        if (dx * dx + dy * dy < 1) canvas.drawRect(x.toFloat(), y.toFloat(), x + 3f, y + 3f, paint)
    }
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 6f
    paint.color = Color.BLACK
    canvas.drawOval(100f, 150f, 500f, 550f, paint)
    paint.style = Paint.Style.FILL
    for (x in listOf(240f, 290f, 340f)) canvas.drawRect(x, 270f, x + 16f, 430f, paint)
    return page
}

/** The same balloon on a larger page: the kernel ignores any that covers more than 22% of one. */
internal fun framedPage(): Bitmap {
    val page = Bitmap.createBitmap(900, 1200, Bitmap.Config.ARGB_8888)
    Canvas(page).apply {
        drawColor(Color.rgb(40, 46, 60))
        drawBitmap(tonedPage(), 150f, 200f, null)
    }
    return page
}

private val balloon = Region(90 / 600f, 140 / 800f, 510 / 600f, 560 / 800f)
private val patches = listOf(Patch(Bubble(0, balloon), Speech("おやすみ", "晚安")))

@RunWith(RobolectricTestRunner::class)
class SpatialCoreTest {
    @After fun restore() = HostSpatialCore.restore()

    private fun render(page: Bitmap, spatial: Boolean) =
        PagePainter.render(page, Bend(), patches, false, spatial = spatial)

    private fun missing() {
        SpatialCore.loader = { throw UnsatisfiedLinkError("missing") }
        SpatialCore.reset()
    }

    @Test fun switchIsOffByDefaultAndSurvivesARestart() = runBlocking {
        val json = Json { ignoreUnknownKeys = true }
        assertFalse(ShelfState().spatialCore)
        assertFalse(json.encodeToString(ShelfState()).contains("spatialCore"))
        assertFalse(json.decodeFromString<ShelfState>("{}").spatialCore)
        val folder = File(RuntimeEnvironment.getApplication().cacheDir, "switch").apply { mkdirs() }
        val store = ReadingStore { folder }
        store.load()
        store.update { it.copy(spatialCore = true) }
        val saved = File(folder, "reading.json")
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!(saved.isFile && saved.readText().contains("spatialCore"))) {
            check(System.nanoTime() < deadline) { "never saved" }
            Thread.sleep(5)
        }
        assertTrue(ReadingStore { folder }.load().spatialCore)
    }

    @Test fun switchedOffPaintingAndDetectionNeverTouchTheLibrary() = runBlocking {
        val loads = AtomicInteger()
        SpatialCore.loader = { loads.incrementAndGet() }
        SpatialCore.reset()
        val images = ComicImages(pagesOf(tonedPage()), false) { error("not a sample") }
        try {
            images.frame(Position(0), Options(ReadingMode.SINGLE), 600, 800, 0, 0f, patches, false)
            images.detect(0, Point(.5f, .45f))
            render(tonedPage(), false)
        } finally {
            images.close()
        }
        assertEquals(0, loads.get())
    }

    @Test fun missingLibraryFallsBackToTheKotlinPipeline() {
        missing()
        val page = tonedPage()
        assertFalse(SpatialCore.available)
        assertNull(SpatialCore.detect(page))
        assertNull(SpatialCore.clean(page, balloon.pixels(page)))
        assertArrayEquals(render(page, false).argb(), render(page, true).argb())
        val images = ComicImages(pagesOf(tonedPage()), false) { error("not a sample") }
        try {
            runBlocking {
                val tap = Point(.5f, .46f)
                assertNotNull(images.detect(0, tap, false))
                assertEquals(images.detect(0, tap, false), images.detect(0, tap, true))
            }
        } finally {
            images.close()
        }
    }

    @Test fun otherLoadFailuresAreContainedToo() {
        SpatialCore.loader = { throw SecurityException("blocked") }
        SpatialCore.reset()
        assertFalse(SpatialCore.available)
        assertNull(SpatialCore.detect(tonedPage()))
    }

    @Test fun kernelLiftsLetteringAndKeepsTheOutline() {
        HostSpatialCore.install()
        val page = tonedPage()
        val rect = balloon.pixels(page)
        val cleaned = checkNotNull(SpatialCore.clean(page, rect))
        assertTrue(cleaned.oval)
        val image = cleaned.image
        assertEquals(rect.width(), image.width)
        assertEquals(0, Color.alpha(image.getPixel(2, 2)))
        assertEquals(0, Color.alpha(image.getPixel(10, rect.height() / 2)))
        // The middle of a stroke is now opaque paper or tone.
        val lifted = image.getPixel(298 - rect.left, 350 - rect.top)
        assertEquals(255, Color.alpha(lifted))
        assertTrue(luminance(lifted) > 60)
        assertFalse(render(page, false).argb().contentEquals(render(page, true).argb()))
        assertFalse(page.isRecycled)
    }

    @Test fun kernelFindsTheBalloon() {
        HostSpatialCore.install()
        val boxes = checkNotNull(SpatialCore.detect(framedPage()))
        val box = boxes.first { it.contains(Point(.5f, .46f)) }
        assertEquals(250 / 900f, box.left, .03f)
        assertEquals(650 / 900f, box.right, .03f)
        assertEquals(350 / 1200f, box.top, .03f)
        assertEquals(750 / 1200f, box.bottom, .03f)
    }

    @Test fun switchedOnDetectionUsesKernelBoxesAndFallsBackWhenItFindsNone() = runBlocking {
        HostSpatialCore.install()
        val tap = Point(.5f, .46f)
        val found = ComicImages(pagesOf(framedPage()), false) { error("not a sample") }
        val oversized = ComicImages(pagesOf(tonedPage()), false) { error("not a sample") }
        try {
            val kernel = checkNotNull(SpatialCore.detect(framedPage())).first { it.contains(tap) }
            assertEquals(kernel, found.detect(0, tap, true))
            // This balloon covers 26% of its page, beyond what the kernel accepts.
            assertTrue(checkNotNull(SpatialCore.detect(tonedPage())).isEmpty())
            val kotlin = oversized.detect(0, tap, false)
            assertNotNull(kotlin)
            assertEquals(kotlin, oversized.detect(0, tap, true))
        } finally {
            found.close()
            oversized.close()
        }
    }

    @Test fun boxesAreClampedAndDegenerateOnesDropped() {
        val boxes = SpatialCore.regions(floatArrayOf(-.1f, 0f, 1.2f, 1f, .5f, .5f, .5f, .9f, .1f, .1f, .2f, .2f))
        assertEquals(listOf(Region(.1f, .1f, .2f, .2f), Region(0f, 0f, 1f, 1f)), boxes)
    }

    @Test fun rejectedArtworkUsesTheKotlinResult() {
        HostSpatialCore.install()
        assertTrue(SpatialCore.available)
        val random = Random(7)
        val page = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
        page.setPixels(IntArray(600 * 800) { random.nextInt() or (0xff shl 24) }, 0, 600, 0, 0, 600, 800)
        assertNull(SpatialCore.clean(page, balloon.pixels(page)))
        assertArrayEquals(render(page, false).argb(), render(page, true).argb())
    }

    @Test fun edgeSizesNeitherCrashNorReachTheKernel() {
        HostSpatialCore.install()
        fun blank(width: Int, height: Int, color: Int = Color.WHITE) =
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        fun all(page: Bitmap) = Rect(0, 0, page.width, page.height)
        for ((width, height) in listOf(1 to 1, 7 to 100, 100 to 7, 8 to 40_000, 40_000 to 8)) {
            val page = blank(width, height)
            assertNull("$width x $height", SpatialCore.detect(page))
            assertNull("$width x $height", SpatialCore.clean(page, all(page)))
        }
        val large = blank(2100, 2000)
        assertNull(SpatialCore.clean(large, all(large)))
        assertNull(SpatialCore.detect(blank(3000, 2700)))
        for (page in listOf(blank(8, 8), blank(8, 5000), blank(5000, 8), blank(700, 900, Color.BLACK), blank(700, 900))) {
            assertNotNull(SpatialCore.detect(page))
            SpatialCore.clean(page, all(page))
        }
        val immutable = Bitmap.createBitmap(tonedPage().argb(), 600, 800, Bitmap.Config.ARGB_8888)
        assertFalse(immutable.isMutable)
        SpatialCore.clean(immutable, all(immutable))
        assertFalse(immutable.isRecycled)
    }

    @Test fun nativeEntryPointsRejectBadArguments() {
        HostSpatialCore.install()
        assertTrue(SpatialCore.available)
        fun method(name: String) = SpatialCore::class.java.declaredMethods.single { it.name == name }
            .apply { isAccessible = true }
        val detect = method("nativeDetect")
        val clean = method("nativeClean")
        assertNull(detect.invoke(SpatialCore, IntArray(10), 100, 100))
        assertNull(detect.invoke(SpatialCore, IntArray(8 * 40_000), 8, 40_000))
        assertNull(detect.invoke(SpatialCore, IntArray(0), -5, 8))
        assertNull(detect.invoke(SpatialCore, IntArray(64), 65536, 65536))
        assertEquals(-1, clean.invoke(SpatialCore, IntArray(400), 20, 20, IntArray(10), ByteArray(400)))
        assertEquals(-1, clean.invoke(SpatialCore, IntArray(400), 20, 20, IntArray(400), ByteArray(10)))
        assertEquals(-1, clean.invoke(SpatialCore, IntArray(10), 20, 20, IntArray(400), ByteArray(400)))
    }

    @Test fun concurrentCallersGetTheSameResults() {
        HostSpatialCore.install()
        val page = tonedPage()
        val rect = balloon.pixels(page)
        val framed = framedPage()
        val boxes = checkNotNull(SpatialCore.detect(framed))
        assertFalse(boxes.isEmpty())
        val pixels = SpatialCore.clean(page, rect)!!.image.argb()
        val pool = Executors.newFixedThreadPool(8)
        try {
            (0 until 40).map {
                pool.submit {
                    assertEquals(boxes, SpatialCore.detect(framed))
                    assertArrayEquals(pixels, SpatialCore.clean(page, rect)!!.image.argb())
                }
            }.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun flippingTheSwitchNeverServesTheOtherEnginesCache() = runBlocking {
        HostSpatialCore.install()
        val images = ComicImages(pagesOf(tonedPage()), false) { error("not a sample") }
        suspend fun paint(spatial: Boolean) = images.frame(
            Position(0), Options(ReadingMode.SINGLE), 600, 800, 0, 0f, patches, false, spatial,
        ).pages.single().image.argb()
        try {
            val before = paint(false)
            val repaired = paint(true)
            assertFalse(before.contentEquals(repaired))
            assertArrayEquals(before, paint(false))
            assertArrayEquals(repaired, paint(true))
        } finally {
            images.close()
        }
    }

    private suspend fun ComicImages.turn(quick: Boolean = true) =
        frame(Position(0), Options(ReadingMode.SINGLE), 600, 800, 0, 0f, patches, false, true, quick)

    @Test fun aTurnShowsOrdinaryLetteringWhileTheKernelIsBusyAndRefinesLater() = runBlocking {
        HostSpatialCore.install()
        val images = ComicImages(pagesOf(tonedPage()), false) { error("not a sample") }
        val release = java.util.concurrent.CountDownLatch(1)
        val busy = java.util.concurrent.CountDownLatch(1)
        val occupant = Thread { SpatialCore.guarded { busy.countDown(); release.await() } }.apply { start() }
        try {
            assertTrue(busy.await(5, TimeUnit.SECONDS))
            val warming = launch(Dispatchers.Default) {
                images.warm(Position(0), Options(ReadingMode.SINGLE), 600, 800, 0, patches, false)
            }
            delay(200)
            assertTrue(warming.isActive)
            val quick = withTimeout(5_000) { images.turn() }
            assertTrue(quick.rough)
            assertArrayEquals(render(tonedPage(), false).argb(), quick.pages.single().image.argb())
            release.countDown()
            warming.join()
            val refined = images.turn()
            assertFalse(refined.rough)
            assertArrayEquals(render(tonedPage(), true).argb(), refined.pages.single().image.argb())
        } finally {
            release.countDown()
            occupant.join()
            images.close()
        }
    }

    @Test fun withoutTheLibraryNothingIsLeftToRefine() = runBlocking {
        missing()
        val images = ComicImages(pagesOf(tonedPage()), false) { error("not a sample") }
        try {
            images.warm(Position(0), Options(ReadingMode.SINGLE), 600, 800, 0, patches, false)
            val frame = images.turn()
            assertFalse(frame.rough)
            assertArrayEquals(render(tonedPage(), false).argb(), frame.pages.single().image.argb())
        } finally {
            images.close()
        }
    }

    @Test fun abandonedPaintingStopsBeforeTheNextBalloon() {
        var checks = 0
        assertThrows(CancellationException::class.java) {
            PagePainter.render(tonedPage(), Bend(), patches + patches, false, spatial = false) {
                if (++checks == 2) throw CancellationException()
            }
        }
        assertEquals(2, checks)
    }

    @Test fun aSmallArtworkBoxNeverTakesTheTapFromABalloon() {
        // Boxes measured on the fourth sample page, where the kernel also boxes parts of a railing.
        fun box(l: Int, t: Int, r: Int, b: Int) = Region(l / 1200f, t / 1600f, r / 1200f, b / 1600f)
        val railing = box(256, 1031, 316, 1097)
        val kernel = box(192, 1068, 452, 1383)
        val kotlin = box(204, 1082, 437, 1375)
        val tap = Point(300 / 1200f, 1090 / 1600f)
        assertEquals(kernel, SpatialCore.pick(listOf(railing, kernel), kotlin, tap))
        assertEquals(kotlin, SpatialCore.pick(listOf(railing), kotlin, tap))
        assertEquals(railing, SpatialCore.pick(listOf(railing, kernel), null, tap))
        assertNull(SpatialCore.pick(listOf(railing), null, Point(.9f, .9f)))
    }

    /** A balloon of [fill] with a black outline on a slate background, lettered in one stroke. */
    private fun colouredPage(fill: Int): Bitmap {
        val page = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(page)
        canvas.drawColor(Color.rgb(70, 80, 100))
        val paint = Paint().apply { color = fill }
        canvas.drawOval(130f, 200f, 470f, 500f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 5f
        paint.color = Color.BLACK
        canvas.drawOval(130f, 200f, 470f, 500f, paint)
        paint.style = Paint.Style.FILL
        canvas.drawRect(290f, 290f, 310f, 410f, paint)
        return page
    }

    private val manual = Region(120 / 600f, 190 / 800f, 480 / 600f, 510 / 800f)

    private fun assertSameAsKotlin(page: Bitmap) {
        val patch = listOf(Patch(Bubble(0, manual), Speech("", "晚安")))
        fun paint(spatial: Boolean) = PagePainter.render(page, Bend(), patch, false, spatial = spatial).argb()
        assertArrayEquals(paint(false), paint(true))
    }

    @Test fun darkAndSaturatedBalloonsKeepTheirOutline() {
        HostSpatialCore.install()
        assertTrue(SpatialCore.available)
        for (fill in listOf(Color.rgb(200, 40, 40), Color.rgb(40, 130, 60), Color.rgb(80, 80, 80))) {
            assertSameAsKotlin(colouredPage(fill))
        }
    }

    @Test fun aHandDrawnBoxOverShadedArtworkStillGetsASlip() {
        HostSpatialCore.install()
        val page = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(page)
        val paint = Paint().apply {
            shader = android.graphics.LinearGradient(
                0f, 0f, 600f, 800f, Color.rgb(250, 200, 160), Color.rgb(60, 90, 160),
                android.graphics.Shader.TileMode.CLAMP,
            )
        }
        canvas.drawPaint(paint)
        paint.shader = null
        paint.color = Color.rgb(30, 30, 30)
        canvas.drawCircle(300f, 350f, 50f, paint)
        // Precondition: the kernel on its own accepts this box and runs to its edges.
        assertTrue(checkNotNull(SpatialCore.clean(page, manual.pixels(page))).spills)
        assertSameAsKotlin(page)
    }

    @Test fun captionBoxesAreNotTreatedAsOvals() {
        HostSpatialCore.install()
        val page = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(page)
        canvas.drawColor(Color.rgb(40, 46, 60))
        val paint = Paint().apply { color = Color.WHITE }
        canvas.drawRect(130f, 200f, 470f, 500f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 5f
        paint.color = Color.BLACK
        canvas.drawRect(130f, 200f, 470f, 500f, paint)
        paint.style = Paint.Style.FILL
        canvas.drawRect(290f, 290f, 310f, 410f, paint)
        assertFalse(checkNotNull(SpatialCore.clean(page, manual.pixels(page))).oval)
    }

    @Test fun nativeWorkIsSerialisedOnAThreadThatRetiresAndContainsErrors() {
        HostSpatialCore.install()
        val running = AtomicInteger()
        val most = AtomicInteger()
        val pool = Executors.newFixedThreadPool(8)
        try {
            (0 until 24).map {
                pool.submit {
                    val name = SpatialCore.guarded {
                        most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                        Thread.sleep(5)
                        running.decrementAndGet()
                        Thread.currentThread().name
                    }
                    assertEquals("spatial-core", name)
                }
            }.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, most.get())
        assertNull(SpatialCore.guarded<Unit> { throw OutOfMemoryError("simulated") })
        val worker = SpatialCore::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(SpatialCore) as ThreadPoolExecutor
        assertTrue(worker.allowsCoreThreadTimeOut())
        assertEquals(30, worker.getKeepAliveTime(TimeUnit.SECONDS))
    }

    @Test fun switchingEnginesNeverReusesTheOtherDetectors() = runBlocking {
        HostSpatialCore.install()
        val tap = Point(.5f, .46f)
        val images = ComicImages(pagesOf(framedPage()), false) { error("not a sample") }
        try {
            val kotlin = checkNotNull(images.detect(0, tap, false))
            val native = checkNotNull(images.detect(0, tap, true))
            assertNotEquals("fixture must tell the engines apart", kotlin, native)
            assertEquals(kotlin, images.detect(0, tap, false))
            assertEquals(native, images.detect(0, tap, true))
        } finally {
            images.close()
        }
    }

    @Test fun longStripsUseTheKernelInPageCoordinates() = runBlocking {
        HostSpatialCore.install()
        val strip = Bitmap.createBitmap(600, 3000, Bitmap.Config.ARGB_8888)
        Canvas(strip).apply {
            drawColor(Color.rgb(40, 46, 60))
            drawBitmap(tonedPage(), null, Rect(100, 2100, 500, 2633), null)
        }
        // The balloon sits at x 167..433, y 2200..2467 of the strip.
        val tap = Point(.5f, 2333 / 3000f)
        val region = Region(160 / 600f, 2193 / 3000f, 440 / 600f, 2474 / 3000f)
        val caption = listOf(Patch(Bubble(0, region), Speech("", "晚安")))
        val images = ComicImages(pagesOf(strip), false) { error("not a sample") }
        suspend fun paint(spatial: Boolean) = images.frame(
            Position(0, .7f), Options(ReadingMode.STRIP), 600, 800, 0, 0f, caption, false, spatial,
        ).pages.single().image.argb()
        try {
            val off = paint(false)
            val on = paint(true)
            assertFalse(off.contentEquals(on))
            assertArrayEquals(off, paint(false))
            assertArrayEquals(on, paint(true))
            val box = checkNotNull(images.detect(0, tap, true))
            assertTrue("$box", box.contains(tap))
            assertEquals(2200 / 3000f, box.top, .02f)
            assertNotEquals(images.detect(0, tap, false), box)
        } finally {
            images.close()
        }
    }

    private fun pagesOf(source: Bitmap) = object : ComicPages {
        override fun decodeBand(page: Int, top: Int, bottom: Int): Bitmap =
            Bitmap.createBitmap(source, 0, top, source.width, bottom - top).copy(Bitmap.Config.ARGB_8888, false)
        override val count = 1
        override fun size(page: Int) = android.util.Size(source.width, source.height)
        override fun decode(page: Int, maxEdge: Int) = checkNotNull(source.copy(Bitmap.Config.ARGB_8888, false))
        override fun close() = Unit
    }
}
