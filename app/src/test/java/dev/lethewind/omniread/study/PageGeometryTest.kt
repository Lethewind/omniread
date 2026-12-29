package dev.lethewind.omniread.study

import dev.lethewind.omniread.Region
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageGeometryTest {
    private val page = PageSize(600, 800)
    private val fit = Viewport(page, 1200, 800)

    @Test fun reverseDragClipsLetterboxAndRejectsEmptyOrTinyArea() {
        assertEquals(Region(0f, 0.25f, 0.75f, 1f), fit.selection(750f, 900f, 40f, 200f, 8f))
        assertNull(fit.selection(10f, 40f, 250f, 400f, 8f))
        assertNull(fit.selection(300f, 50f, 307f, 780f, 8f))
        assertEquals(wholePage, fit.selection(0f, 0f, 1200f, 800f, 8f))
    }

    @Test fun zoomKeepsAnchorAndPanClampsAtBothEdges() {
        val portrait = Viewport(page, 600, 800)
        val target = Region(0.25f, 0.5f, 0.5f, 0.75f)
        val zoomed = portrait.zoomBy(3f, 150f, 400f)
        val anchor = zoomed.box(target)
        assertEquals(150f, anchor.left, 0.001f)
        assertEquals(400f, anchor.top, 0.001f)
        val moved = zoomed.pan(-100f, 120f)
        val box = moved.box(target)
        val selection = moved.selection(box.right, box.top, box.left, box.bottom, 8f)!!
        assertEquals(target.left, selection.left, 0.00001f)
        assertEquals(target.bottom, selection.bottom, 0.00001f)
        assertEquals(PageBox(0f, 0f, 1800f, 2400f), moved.pan(5000f, 5000f).box(wholePage))
        assertEquals(PageBox(-1200f, -1600f, 600f, 800f), moved.pan(-5000f, -5000f).box(wholePage))
        assertEquals(1f, moved.zoomBy(0.01f).zoom)
    }

    @Test fun jumpToCropAndResizePreservePageCoordinates() {
        val target = Region(0.375f, 0.25f, 0.625f, 0.5f)
        val focused = fit.focus(target)
        assertTrue(focused.zoom > 1f)
        val frame = focused.resize(600, 1000)
        val selected = frame.box(target)
        assertEquals(300f, (selected.left + selected.right) / 2f, 0.001f)
        assertEquals(500f, (selected.top + selected.bottom) / 2f, 0.001f)
        assertEquals(Raster(1152f, 1024f, 768, 1024, 5.12f), page.crop(target, 1024))
    }

    @Test fun largeZoomOnlyRequestsVisibleTilesAndPanReusesNeighbors() {
        val frame = fit.zoomBy(50f)
        assertEquals(16f, frame.zoom)
        val tiles = frame.visibleTiles()
        assertTrue(tiles.size in 4..12)
        assertTrue(tiles.all { it.width <= 512 && it.height <= 512 && it.scale == 16f })
        val boxes = tiles.map { frame.box(it) }
        assertTrue(boxes.all { it.right > 0 && it.left < 1200 && it.bottom > 0 && it.top < 800 })
        assertTrue(boxes.minOf { it.left } <= 0 && boxes.maxOf { it.right } >= 1200)
        assertTrue(boxes.minOf { it.top } <= 0 && boxes.maxOf { it.bottom } >= 800)
        assertTrue(frame.pan(-280f, 0f).visibleTiles().any { it in tiles })
        assertEquals(Raster(512f, 512f, 88, 288, 1f), fit.visibleTiles().last())
    }

    @Test fun partialTileAndPreviewMapTheSamePdfPointAtFractionalZoom() {
        val current = fit.zoomBy(2.02f).pan(75f, -80f)
        val tile = current.visibleTiles().last()
        val projected = current.box(tile)
        val x = tile.x / (page.width * tile.scale)
        val y = tile.y / (page.height * tile.scale)
        val point = current.box(Region(x, y, 1f, 1f))
        assertEquals(point.left, projected.left, 0.001f)
        assertEquals(point.top, projected.top, 0.001f)
        assertTrue(tile.scale >= current.zoom)
    }

    @Test fun swipeLeavesAZoomedPageOnlyAtItsVisibleEdge() {
        assertTrue(fit.leftEdge && fit.rightEdge)
        val zoomed = Viewport(page, 600, 800).zoomBy(2f)
        assertFalse(zoomed.leftEdge || zoomed.rightEdge)
        assertTrue(zoomed.pan(5000f, 0f).run { leftEdge && !rightEdge })
        assertTrue(zoomed.pan(-5000f, 0f).run { rightEdge && !leftEdge })
        // A tall sheet that still fits sideways has nothing to pan to.
        assertTrue(fit.zoomBy(1.5f).run { leftEdge && rightEdge })
    }
}
