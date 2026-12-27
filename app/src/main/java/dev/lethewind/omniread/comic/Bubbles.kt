package dev.lethewind.omniread.comic

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.core.graphics.get
import dev.lethewind.omniread.Region
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class Bubble(val page: Int, val box: Region)
internal data class Speech(val ja: String, val zh: String, val manual: Boolean = false)
internal data class Patch(val bubble: Bubble, val speech: Speech)

internal fun Region.pixels(image: Bitmap): Rect {
    val x = (left * image.width).roundToInt().coerceIn(0, image.width - 1)
    val y = (top * image.height).roundToInt().coerceIn(0, image.height - 1)
    return Rect(
        x, y,
        (right * image.width).roundToInt().coerceIn(x + 1, image.width),
        (bottom * image.height).roundToInt().coerceIn(y + 1, image.height),
    )
}

internal fun Bitmap.crop(box: Region): Bitmap {
    val rect = box.pixels(this)
    return Bitmap.createBitmap(this, rect.left, rect.top, rect.width(), rect.height())
}

internal fun luminance(color: Int) =
    ((color shr 16 and 255) * 77 + (color shr 8 and 255) * 150 + (color and 255) * 29) shr 8

internal object BrightBubbles {
    // A tap may land on ink. Sample the surrounding paper to recover muted or tinted balloons.
    fun around(image: Bitmap, point: Point): Region? {
        val step = (min(image.width, image.height) / 100).coerceAtLeast(1)
        val centerX = (point.x * image.width).toInt()
        val centerY = (point.y * image.height).toInt()
        val levels = buildList {
            for (dy in -3..3) for (dx in -3..3) {
                val x = (centerX + dx * step).coerceIn(0, image.width - 1)
                val y = (centerY + dy * step).coerceIn(0, image.height - 1)
                add(luminance(image[x, y]))
            }
        }.sorted()
        val paper = levels[levels.size * 3 / 4]
        if (paper !in 136..219) return null
        return detect(image, paper - 16).firstOrNull { it.contains(point) }
    }

    fun detect(image: Bitmap, threshold: Int = 204): List<Region> {
        val scale = min(1f, 720f / max(image.width, image.height))
        val w = (image.width * scale).roundToInt().coerceAtLeast(1)
        val h = (image.height * scale).roundToInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(image, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== image) small.recycle()
        val bright = BooleanArray(w * h) {
            val color = pixels[it]
            (color ushr 24) >= 180 && luminance(color) >= threshold
        }
        val queue = IntArray(w * h)
        val boxes = mutableListOf<Region>()
        var tail = 0
        fun visit(index: Int) {
            if (bright[index]) {
                bright[index] = false
                queue[tail++] = index
            }
        }

        // A tapped character may be a dark hole in the component. Hit-test its whole box.
        for (seed in bright.indices) {
            if (!bright[seed]) continue
            tail = 0
            visit(seed)
            var start = 0
            var left = w
            var right = 0
            var top = h
            var bottom = 0
            while (start < tail) {
                val index = queue[start++]
                val x = index % w
                val y = index / w
                left = min(x, left)
                right = max(x + 1, right)
                top = min(y, top)
                bottom = max(y + 1, bottom)
                if (x > 0) visit(index - 1)
                if (x + 1 < w) visit(index + 1)
                if (y > 0) visit(index - w)
                if (y + 1 < h) visit(index + w)
            }
            val width = right - left
            val height = bottom - top
            val area = width * height
            if (width < 10 || height < 10 || area < w * h * .0008f || area > w * h * .42f) continue
            if (tail < area * .38f || width.toFloat() !in height * .14f..height * 7f) continue
            boxes += Region(left.toFloat() / w, top.toFloat() / h, right.toFloat() / w, bottom.toFloat() / h)
        }
        return boxes.sortedBy { (it.right - it.left) * (it.bottom - it.top) }
    }

    fun manual(point: Point): Region {
        val left = (point.x - .14f).coerceIn(0f, .72f)
        val top = (point.y - .10f).coerceIn(0f, .8f)
        return Region(left, top, left + .28f, top + .2f)
    }
}

internal class BoxDrag private constructor(
    val bubble: Bubble,
    private val origin: Point,
    private val horizontal: Int,
    private val vertical: Int,
) {
    companion object {
        fun begin(bubble: Bubble, slot: Slot, x: Float, y: Float, radius: Float): BoxDrag? {
            val box = bubble.box
            val origin = slot.normalized(x, y)
            val left = abs(origin.x - box.left) <= abs(origin.x - box.right)
            val top = abs(origin.y - box.top) <= abs(origin.y - box.bottom)
            val handle = slot.project(if (left) box.left else box.right, if (top) box.top else box.bottom)
            if (abs(handle.x - x) <= radius && abs(handle.y - y) <= radius) {
                return BoxDrag(bubble, origin, if (left) -1 else 1, if (top) -1 else 1)
            }
            return if (box.contains(origin)) BoxDrag(bubble, origin, 0, 0) else null
        }
    }

    fun update(point: Point): Bubble {
        val box = bubble.box
        val dx = point.x - origin.x
        val dy = point.y - origin.y
        val width = box.right - box.left
        val height = box.bottom - box.top
        if (horizontal == 0) {
            val left = (box.left + dx).coerceIn(0f, 1 - width)
            val top = (box.top + dy).coerceIn(0f, 1 - height)
            return bubble.copy(box = Region(left, top, left + width, top + height))
        }
        val minWidth = min(.03f, width)
        val minHeight = min(.025f, height)
        return bubble.copy(box = Region(
            if (horizontal < 0) (box.left + dx).coerceIn(0f, box.right - minWidth) else box.left,
            if (vertical < 0) (box.top + dy).coerceIn(0f, box.bottom - minHeight) else box.top,
            if (horizontal > 0) (box.right + dx).coerceIn(box.left + minWidth, 1f) else box.right,
            if (vertical > 0) (box.bottom + dy).coerceIn(box.top + minHeight, 1f) else box.bottom,
        ))
    }
}
