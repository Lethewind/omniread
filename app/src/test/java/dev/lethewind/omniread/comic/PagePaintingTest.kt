package dev.lethewind.omniread.comic

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.text.TextPaint
import android.graphics.Paint
import dev.lethewind.omniread.ChatServer
import dev.lethewind.omniread.Engine
import dev.lethewind.omniread.Endpoint
import dev.lethewind.omniread.Inference
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.VisionBridge
import dev.lethewind.omniread.library.ComicFile
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

internal const val SAMPLE = """[
    {"page":0,"left":0.1,"top":0.1,"right":0.4,"bottom":0.3,"ja":"ありがとう","zh":"谢谢你！"}
]"""
internal val sampleBox = Region(.1f, .1f, .4f, .3f)
internal val tint = Color.rgb(255, 244, 220)

internal fun comicPage(): Bitmap {
    val page = Bitmap.createBitmap(1000, 1400, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(page)
    canvas.drawColor(Color.rgb(32, 42, 64))
    val paint = Paint().apply { color = tint }
    canvas.drawRoundRect(100f, 140f, 400f, 420f, 44f, 44f, paint)
    canvas.drawOval(620f, 800f, 880f, 1050f, paint)
    paint.color = Color.BLACK
    canvas.drawRect(230f, 190f, 270f, 370f, paint)
    return page
}

@RunWith(RobolectricTestRunner::class)
class PagePaintingTest {
    @Test fun tapOnTintedBalloonSendsOnlyCropAndReopeningUsesModelScopedDiskCache() = runBlocking {
        val page = Bitmap.createBitmap(500, 600, Bitmap.Config.ARGB_8888)
        page.eraseColor(Color.DKGRAY)
        Canvas(page).apply {
            drawOval(100f, 120f, 300f, 300f, Paint().apply { color = Color.rgb(180, 183, 180) })
            drawRect(195f, 180f, 205f, 250f, Paint().apply { color = Color.BLACK })
        }
        val tap = Point(.4f, .35f)
        assertTrue(BrightBubbles.detect(page).isEmpty())
        val bubble = Bubble(0, checkNotNull(BrightBubbles.around(page, tap)))
        assertEquals(200, page.crop(bubble.box).width)
        val folder = File(RuntimeEnvironment.getApplication().cacheDir, "model-bubbles")
        ChatServer().use { server ->
            val bridge = VisionBridge()
            val endpoint = Endpoint(Engine.OPENAI, server.url("/").toString(), "reader", "vision")
            bridge.configure(endpoint)
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"晚安"}}]}"""))
            suspend fun translate() = ComicTranslator(BubbleCache(folder)).translate(
                bridge.active, bubble, null, false,
            ) { page.crop(bubble.box) }
            assertEquals("晚安", translate()?.zh)
            val body = JSONObject(server.requests.single().body.readUtf8())
            assertEquals("vision", body.getString("model"))
            val parts = body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            val url = parts.getJSONObject(1).getJSONObject("image_url").getString("url")
            val jpg = java.util.Base64.getDecoder().decode(url.substringAfter(','))
            val sent = android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
            assertEquals(200, sent.width)
            assertEquals(180, sent.height)
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"新译文"}}]}"""))
            assertEquals("晚安", translate()?.zh)
            assertEquals(1, server.requests.size)
            bridge.configure(endpoint.copy(visionModel = "other"))
            assertEquals("新译文", translate()?.zh)
            assertEquals(2, server.requests.size)
        }
    }

    @Test fun longStripRendersASharpBandWithOriginalPageBubbleCoordinates() = runBlocking {
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "long-strip.png")
        val source = Bitmap.createBitmap(640, 8000, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLACK)
        Canvas(source).drawRect(100f, 4280f, 300f, 4480f, Paint().apply { color = Color.WHITE })
        file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        source.recycle()
        val images = ComicImages(ComicFile.open(file), false) { error("not a sample") }
        try {
            val frame = images.frame(Position(0, .5f), Options(ReadingMode.STRIP), 640, 740, 0, 0f, emptyList(), false)
            val page = frame.pages.single()
            assertEquals(640, page.image.width)
            assertTrue(page.image.height in 740..1600)
            val point = Point(200f / 640f, 4380f / 8000f)
            val screen = page.slot.project(point.x, point.y)
            val local = checkNotNull(page.drawing.hit(screen.x, screen.y))
            val y = (local.y * page.drawing.height).roundToInt()
            assertTrue(Color.red(page.image.getPixel(200, y)) > 220)
            val box = checkNotNull(images.detect(0, point))
            assertEquals(4280f / 8000, box.top, .001f)
            val crop = images.crop(Bubble(0, box))
            assertTrue(crop.width in 196..204 && crop.height in 196..204)
            assertEquals(Color.WHITE, crop.getPixel(100, 100))
        } finally {
            images.close()
        }
    }

    @Test fun connectedComponentsFindTheBalloonWhenTheTapIsOnDarkInk() {
        val page = comicPage()
        val regions = BrightBubbles.detect(page)
        assertEquals(2, regions.size)
        val hit = regions.single { it.contains(Point(.25f, .2f)) }
        assertEquals(.1f, hit.left, .004f)
        assertEquals(.1f, hit.top, .004f)
        assertEquals(.4f, hit.right, .004f)
        assertEquals(.3f, hit.bottom, .004f)
        assertEquals(tint, PagePainter.paper(page, hit))
        assertTrue(regions.none { it.contains(Point(.5f, .45f)) })
        val crop = page.crop(sampleBox)
        assertEquals(300, crop.width)
        assertEquals(280, crop.height)
        assertEquals(Color.BLACK, crop.getPixel(150, 140))
        assertEquals(1f, BrightBubbles.manual(Point(1f, 1f)).right, .0001f)
    }

    @Test fun warpedTranslationKeepsPaperAndArtOutsideTheSelectedBoxAndChangesReadingOrder() {
        val source = comicPage()
        val bend = Bend(.5f, .5f)
        val before = PagePainter.render(source, bend, emptyList(), false)
        val patch = Patch(Bubble(0, sampleBox), Speech("ありがとう", "谢谢你！"))
        val horizontal = PagePainter.render(source, bend, listOf(patch), false)
        val vertical = PagePainter.render(source, bend, listOf(patch), true)
        assertEquals(0, Color.alpha(before.getPixel(20, 2)))
        assertEquals(255, Color.alpha(before.getPixel(20, 80)))
        var changed = 0
        var reflowed = 0
        var ink = 0
        for (y in 2 until source.height step 4) for (x in 2 until source.width step 4) {
            val u = x.toFloat() / source.width
            val v = bend.inverse(u, y.toFloat() / source.height)
            val old = before.getPixel(x, y)
            val new = horizontal.getPixel(x, y)
            if (u !in 0.098f..0.402f || v !in 0.098f..0.302f) {
                assertEquals(old, new)
            } else {
                if (old != new) changed++
                if (new != vertical.getPixel(x, y)) reflowed++
                if (luminance(new) < 90) ink++
            }
        }
        assertTrue("overlay did not replace the source ink", changed > 200)
        assertTrue("missing translated ink", ink > 30)
        assertTrue("vertical setting did not reflow glyphs", reflowed > 50)
        val paperY = (bend.project(.25f, .145f) * source.height).toInt()
        val blended = luminance(horizontal.getPixel(250, paperY))
        assertTrue(blended > luminance(before.getPixel(250, paperY)))
        // The original lettering must not show through the translation.
        assertEquals(tint, horizontal.getPixel(250, paperY))
        assertEquals(luminance(tint), blended)
        assertEquals(Color.BLACK, source.getPixel(250, 203))
    }

    @Test fun letteringKeepsTheOutlineAndUsesAnOpaqueSlipOverArtwork() {
        val page = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(page)
        canvas.drawColor(Color.WHITE)
        val outline = Paint().apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 8f }
        canvas.drawOval(120f, 120f, 480f, 380f, outline)
        canvas.drawRect(285f, 170f, 315f, 190f, Paint().apply { color = Color.BLACK })
        val flat = Bend(.5f, 0f)
        fun paint(box: Region) = PagePainter.render(page, flat, listOf(Patch(Bubble(0, box), Speech("", "好"))), false)
        // Bend is constant across this page. Compare at the same projected heights.
        fun Bitmap.at(x: Int, y: Int) = getPixel(x, (flat.project(x / 1000f, y / 1000f) * 1000).toInt())
        val oval = paint(Region(.1f, .1f, .5f, .4f))
        assertTrue("outline was erased", luminance(oval.at(300, 120)) < 60)
        assertEquals("ink remains", Color.WHITE, oval.at(300, 180))

        val stripes = Paint()
        for (x in 600 until 900 step 20) {
            stripes.color = if (x / 20 % 3 == 0) Color.rgb(40, 60, 120) else Color.rgb(180, 90, 60)
            canvas.drawRect(x.toFloat(), 600f, x + 20f, 800f, stripes)
        }
        val slip = paint(Region(.6f, .6f, .9f, .8f))
        val row = (640..860 step 5).map { slip.at(it, 640) }.toSet()
        assertEquals("artwork shows through $row", 1, row.size)
    }

    @Test fun sampleIsOptInAndCanBeMissingOrInvalid() {
        assertTrue(sampleScript(false) { error("unexpected sample read") }.isEmpty())
        assertTrue(sampleScript(true) { throw IOException() }.isEmpty())
        assertTrue(sampleScript(true) { "{" }.isEmpty())
        assertTrue(sampleScript(true) { SAMPLE.replace("0.1", "-0.1") }.isEmpty())
        val script = sampleScript(true) { SAMPLE }
        assertEquals(Speech("ありがとう", "谢谢你！"), script[Bubble(0, sampleBox)])
        assertNull(script[Bubble(1, sampleBox)])
    }

    @Test fun localDictionaryRecognizesCleanLetteringAndRejectsUnmatchedInput() {
        val image = lettering()
        assertEquals("谢谢", JapaneseDictionary.recognize(image)?.zh)
        assertEquals("谢谢！", JapaneseDictionary.lookup(" ありがとう！ ")?.zh)
        assertEquals("你没事吧？", JapaneseDictionary.lookup("大丈夫ですか？")?.zh)
        assertNull(JapaneseDictionary.lookup("未収録の単語"))
        image.eraseColor(Color.WHITE)
        assertNull(JapaneseDictionary.recognize(image))
    }

    @Test fun remoteGetsOnlyTheCropAndCachesByEngineWhileUnavailableFallsBackLocally() {
        runBlocking(Dispatchers.IO) {
            val page = comicPage()
            val bubble = Bubble(0, sampleBox)
            val sample = Speech("ありがとう", "谢谢")
            var calls = 0
            val ai = object : Inference {
                override var engine = Engine.OPENAI
                override var revision = 0L
                override suspend fun ask(prompt: String, image: Bitmap?): String? {
                    calls++
                    assertTrue(prompt.contains("简体中文"))
                    if (engine == Engine.OPENAI) {
                        assertEquals(300, image!!.width)
                        assertEquals(280, image.height)
                        return if (revision == 0L) "  多谢！  " else "感谢！"
                    }
                    if (calls == 3) return null
                    throw IOException()
                }
            }
            val translator = ComicTranslator()
            assertEquals(sample, translator.translate(ai, bubble, sample, true) { error("sample should skip crop") })
            assertEquals(0, calls)
            assertEquals("多谢！", translator.translate(ai, bubble, null, false) { page.crop(sampleBox) }?.zh)
            assertEquals("多谢！", translator.translate(ai, bubble, null, false) { error("missed cache") }?.zh)
            assertEquals(1, calls)
            ai.revision++
            assertEquals("感谢！", translator.translate(ai, bubble, null, false) { page.crop(sampleBox) }?.zh)
            ai.engine = Engine.HOMEWIN
            assertEquals(sample, translator.translate(ai, bubble, sample, false) { page.crop(sampleBox) })
            assertEquals("谢谢", translator.translate(ai, bubble.copy(page = 1), null, false) { lettering() }?.zh)
            ai.engine = Engine.OFFLINE
            assertEquals("谢谢", translator.translate(ai, bubble.copy(page = 1), null, false) { error("missed offline cache") }?.zh)
            assertEquals(4, calls)
        }
    }

    private fun lettering(): Bitmap {
        val image = Bitmap.createBitmap(320, 112, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 48f }
        Canvas(image).drawText("ありがとう", 40f, 73f, paint)
        return image
    }

    @Test fun linesBreakBetweenWordsAndNeverExceedTheirLimits() {
        val paint = TextPaint().apply { textSize = 20f }
        val words = PagePainter.words("下一页里，会有怎样的星星在等着呢？")
        val lines = checkNotNull(PagePainter.phrases(words, paint, 110f, 5, true)).split('\n')
        assertEquals("下一页里，会有怎样的星星在等着呢？", lines.joinToString(""))
        assertEquals("下一页里，", lines.first())
        assertTrue(lines.size <= 5 && lines.all { paint.measureText(it) <= 110f })
        assertTrue(lines.none { it.startsWith("页") || it.endsWith("在") })
        assertNull(PagePainter.phrases(words, paint, 110f, 2, true))
        val calm = checkNotNull(PagePainter.phrases(PagePainter.words("就今晚，我们在这里静静读下去吧。"), paint, 105f, 4, true))
        assertEquals("就今晚，\n我们在这里\n静静读\n下去吧。", calm)
        assertNull(PagePainter.phrases(PagePainter.words("手动\n换行"), paint, 110f, 5, false))
    }
}
