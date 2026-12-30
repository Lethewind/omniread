package dev.lethewind.omniread.study

import android.graphics.Bitmap
import dev.lethewind.omniread.Region
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SpotlightTest {
    @Test fun strengthRisesPulsesOnceAndFadesOutWithoutJumps() {
        assertEquals(0f, Spotlight.strength(-1), 0f)
        assertEquals(0f, Spotlight.strength(0), 0f)
        assertEquals(1f, Spotlight.strength(180), .001f)
        assertEquals(.6f, Spotlight.strength(790), .001f)
        assertEquals(1f, Spotlight.strength(1400), .001f)
        assertEquals(0f, Spotlight.strength(Spotlight.DURATION), 0f)
        val steps = (0..Spotlight.DURATION).map(Spotlight::strength)
        assertTrue(steps.all { it in 0f..1f })
        assertTrue(steps.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) < .02f })
        assertTrue(steps.drop(1400).zipWithNext().all { (a, b) -> b <= a })
    }

    @Test fun pointsBecomePageFractionsAndStayOnThePage() {
        val page = PageSize(600, 800)
        assertEquals(Region(.25f, .5f, .5f, .75f), page.region(PageBox(150f, 400f, 300f, 600f)))
        assertEquals(Region(0f, 0f, .5f, 1f), page.region(PageBox(-20f, -5f, 300f, 900f)))
        assertNull(page.region(PageBox(610f, 10f, 700f, 40f)))
        assertNull(page.region(PageBox(10f, 10f, 10f, 40f)))
    }

    @Test fun aMarkedLineCoversTheSamePointsAtEveryZoomAndScrollOffset() {
        val page = PageSize(600, 800)
        // The second column of a two-column page.
        val line = page.region(PageBox(330f, 200f, 540f, 214f))!!
        for (zoom in listOf(1f, 1.25f, 1.5f)) for ((dx, dy) in listOf(0f to 0f, 90f to 60f, -120f to -75f)) {
            val frame = Viewport(page, 600, 800).zoomBy(zoom).pan(dx, dy)
            val sheet = frame.box(wholePage)
            val box = frame.box(line)
            assertEquals(sheet.left + 330f * zoom, box.left, .01f)
            assertEquals(sheet.top + 200f * zoom, box.top, .01f)
            assertEquals(sheet.left + 540f * zoom, box.right, .01f)
            assertEquals(sheet.top + 214f * zoom, box.bottom, .01f)
        }
    }

    @Test fun matchesMarkTheirOwnLinesAcrossBreaksAndColumns() {
        fun at(row: Int, right: Boolean = false) =
            if (right) Region(.55f, row / 10f, .9f, row / 10f + .05f) else Region(.1f, row / 10f, .45f, row / 10f + .05f)
        val lines = listOf(
            "Coral reefs and geome-" to at(1), "try of a page" to at(2),
            "nothing here" to at(1, true), "CORAL cover" to at(2, true),
        )
        assertEquals(listOf(at(1), at(2, true)), matchedRegions("coral", lines))
        assertEquals(listOf(at(1), at(2)), matchedRegions("geometry", lines))
        assertTrue(matchedRegions("missing", lines).isEmpty())
        assertTrue(matchedRegions("  ", lines).isEmpty())
        val many = List(60) { "word" to Region(0f, it / 100f, 1f, (it + 1) / 100f) }
        assertEquals(24, matchedRegions("word", many).size)
    }

    @Test fun bitmapsStayWithinTheirLimitsAndStaleTilesGo() {
        fun image() = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val cache = PageBitmaps(previewBytes = 80_000, tileBytes = 120_000)
        for (page in 0..2) cache.putPreview(page, image())
        assertNull(cache.preview(0))
        assertNotNull(cache.preview(1))
        fun raster(scale: Float) = Raster(0f, 0f, 100, 100, scale)
        for (page in 0..3) cache.putTile(page, raster(1f), image())
        assertNull(cache.tile(0, raster(1f)))
        cache.putTile(3, raster(2f), image())
        cache.retainTiles { page, tile -> page == 3 && tile.scale == 2f }
        assertNull(cache.tile(3, raster(1f)))
        assertNull(cache.tile(2, raster(1f)))
        assertNotNull(cache.tile(3, raster(2f)))
        cache.clear()
        assertNull(cache.tile(3, raster(2f)))
        assertNull(cache.preview(2))
    }
}
