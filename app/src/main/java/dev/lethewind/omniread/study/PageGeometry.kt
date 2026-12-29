package dev.lethewind.omniread.study

import dev.lethewind.omniread.Region
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal val wholePage = Region(0f, 0f, 1f, 1f)

internal data class PageSize(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0)
    }

    fun crop(region: Region, maxEdge: Int): Raster {
        val w = width * (region.right - region.left)
        val h = height * (region.bottom - region.top)
        val scale = maxEdge / max(w, h)
        return Raster(
            region.left * width * scale, region.top * height * scale,
            (w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1),
            scale,
        )
    }
}

/** Pixel offsets in a raster of the entire PDF page at [scale] pixels per point. */
internal data class Raster(val x: Float, val y: Float, val width: Int, val height: Int, val scale: Float)

internal data class PageBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

internal class Viewport(
    val page: PageSize,
    private val width: Int,
    private val height: Int,
    val zoom: Float = 1f,
    centerX: Float = 0.5f,
    centerY: Float = 0.5f,
) {
    private val fit = min(width.toFloat() / page.width, height.toFloat() / page.height)
    private val scale = fit * zoom
    private val pageWidth = page.width * scale
    private val pageHeight = page.height * scale
    private val left = offset(width, pageWidth, centerX)
    private val top = offset(height, pageHeight, centerY)

    private fun offset(view: Int, extent: Float, center: Float): Float =
        if (view >= extent) (view - extent) / 2f
        else (view / 2f - center * extent).coerceIn(view - extent, 0f)

    private fun pageX(x: Float) = (x - left) / pageWidth
    private fun pageY(y: Float) = (y - top) / pageHeight

    /** Whether the sheet cannot move further to show more on that side. */
    val leftEdge get() = left >= -0.5f
    val rightEdge get() = left + pageWidth <= width + 0.5f

    fun resize(w: Int, h: Int) =
        Viewport(page, w, h, zoom, pageX(width / 2f), pageY(height / 2f))

    fun pan(dx: Float, dy: Float) =
        Viewport(page, width, height, zoom, pageX(width / 2f - dx), pageY(height / 2f - dy))

    fun zoomBy(factor: Float, x: Float = width / 2f, y: Float = height / 2f): Viewport {
        val next = (zoom * factor).coerceIn(1f, MAX_ZOOM)
        return Viewport(
            page, width, height, next,
            pageX(x) + (width / 2f - x) / (page.width * fit * next),
            pageY(y) + (height / 2f - y) / (page.height * fit * next),
        )
    }

    fun focus(region: Region): Viewport {
        val horizontal = width / (page.width * fit * (region.right - region.left))
        val vertical = height / (page.height * fit * (region.bottom - region.top))
        return Viewport(
            page, width, height, (min(horizontal, vertical) * 0.88f).coerceIn(1f, MAX_ZOOM),
            (region.left + region.right) / 2, (region.top + region.bottom) / 2,
        )
    }

    fun box(region: Region) = PageBox(
        left + region.left * pageWidth, top + region.top * pageHeight,
        left + region.right * pageWidth, top + region.bottom * pageHeight,
    )

    fun selection(x0: Float, y0: Float, x1: Float, y1: Float, minPixels: Float): Region? {
        val l = pageX(min(x0, x1)).coerceIn(0f, 1f)
        val t = pageY(min(y0, y1)).coerceIn(0f, 1f)
        val r = pageX(max(x0, x1)).coerceIn(0f, 1f)
        val b = pageY(max(y0, y1)).coerceIn(0f, 1f)
        if ((r - l) * pageWidth < minPixels || (b - t) * pageHeight < minPixels) return null
        return Region(l, t, r, b)
    }

    fun box(tile: Raster): PageBox {
        val ratio = scale / tile.scale
        return PageBox(
            left + tile.x * ratio, top + tile.y * ratio,
            left + (tile.x + tile.width) * ratio, top + (tile.y + tile.height) * ratio,
        )
    }

    fun visibleTiles(): List<Raster> {
        // Round up to share cached tiles across small pinch movements.
        val resolution = fit * ceil(zoom * 8f) / 8f
        val ratio = resolution / scale
        val rasterWidth = ceil(page.width * resolution).toInt()
        val rasterHeight = ceil(page.height * resolution).toInt()
        fun start(origin: Float) = max(0, floor(-origin * ratio / TILE).toInt() * TILE)
        val endX = min(rasterWidth, ceil((width - left) * ratio).toInt())
        val endY = min(rasterHeight, ceil((height - top) * ratio).toInt())
        return buildList {
            for (y in start(top) until endY step TILE) {
                for (x in start(left) until endX step TILE) {
                    add(Raster(x.toFloat(), y.toFloat(), min(TILE, rasterWidth - x),
                        min(TILE, rasterHeight - y), resolution))
                }
            }
        }
    }

    companion object {
        private const val MAX_ZOOM = 16f
        private const val TILE = 512
    }
}
