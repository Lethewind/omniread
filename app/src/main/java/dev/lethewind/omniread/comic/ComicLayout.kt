package dev.lethewind.omniread.comic

import dev.lethewind.omniread.Region
import kotlin.math.min
import kotlinx.serialization.Serializable

@Serializable
enum class ReadingMode(val title: String) {
    SPREAD("双页"), SINGLE("单页"), STRIP("条漫")
}

@Serializable
data class Options(
    val mode: ReadingMode = ReadingMode.SPREAD,
    val rtl: Boolean = true,
    val cover: Boolean = true,
) {
    fun turnForSide(side: Int) = if (rtl) -side else side
}

@Serializable
data class ComicView(val options: Options, val fraction: Float)

// Fraction of the anchored page above the viewport. A short final page can start below its top.
internal data class Position(val page: Int, val fraction: Float = 0f)
internal data class Point(val x: Float, val y: Float)

// One continuous arc across a spread. Strip pages use the same vertical displacement at
// their shared edge, independent of page height. All coordinates are in unbent page units.
internal data class Bend(val start: Float = 0f, val span: Float = 1f, val stripExtra: Float = 0f) {
    private fun inset(u: Float): Float {
        val x = (start + span * u) * 2 - 1
        return (1 - x * x) * if (stripExtra > 0f) stripExtra else .022f
    }

    fun project(u: Float, v: Float): Float {
        val dy = inset(u)
        return if (stripExtra > 0f) v + dy else v + dy * (1 - 2 * v)
    }

    fun inverse(u: Float, y: Float): Float {
        val dy = inset(u)
        return if (stripExtra > 0f) y - dy else (y - dy) / (1 - 2 * dy)
    }
}

internal data class Slot(
    val page: Int,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val bend: Bend,
) {
    val bottom get() = top + height * (1 + bend.stripExtra)

    fun project(u: Float, v: Float) = Point(left + width * u, top + height * bend.project(u, v))

    fun normalized(x: Float, y: Float): Point {
        val u = (x - left) / width
        return Point(u, bend.inverse(u.coerceIn(0f, 1f), (y - top) / height))
    }

    fun hit(x: Float, y: Float) = normalized(x, y).takeIf { it.x in 0f..1f && it.y in 0f..1f }
}

internal data class Layout(val position: Position, val slots: List<Slot>)

// Metadata is fetched lazily on the same IO worker as decoding. Greedy pairing must start
// at the cover even for a backwards jump, as a landscape page resets the parity.
internal class ComicLayout(val count: Int, private val aspect: (Int) -> Float) {
    private val ratios = mutableMapOf<Int, Float>()
    private val spreads = mutableListOf<IntRange>()
    private var separateCover = true

    private fun ratio(page: Int) = ratios.getOrPut(page) {
        aspect(page).also { require(it.isFinite() && it > 0f) }
    }

    private fun spread(page: Int, cover: Boolean, turns: Int): IntRange {
        if (separateCover != cover) {
            spreads.clear()
            separateCover = cover
        }
        fun extend() {
            val first = (spreads.lastOrNull()?.last ?: -1) + 1
            val pair = !(first == 0 && cover) && first + 1 < count &&
                ratio(first) <= 1f && ratio(first + 1) <= 1f
            spreads += first..(if (pair) first + 1 else first)
        }
        while (spreads.isEmpty() || spreads.last().last < page) extend()
        val current = spreads.binarySearch {
            when {
                it.last < page -> -1
                it.first > page -> 1
                else -> 0
            }
        }
        val target = (current + turns).coerceAtLeast(0)
        while (target >= spreads.size && spreads.last().last < count - 1) extend()
        return spreads[target.coerceAtMost(spreads.lastIndex)]
    }

    fun arrange(
        position: Position,
        options: Options,
        width: Float,
        height: Float,
        turns: Int = 0,
        scroll: Float = 0f,
    ): Layout {
        require(count > 0 && width > 0 && height > 0)
        val page = position.page.coerceIn(0, count - 1)
        if (options.mode == ReadingMode.STRIP) {
            return strip(page, position.fraction, width, height, scroll + turns * height * .88f)
        }

        val range = if (options.mode == ReadingMode.SPREAD) {
            spread(page, options.cover, turns)
        } else {
            val single = (page + turns).coerceIn(0, count - 1)
            single..single
        }
        val order = if (options.rtl) range.reversed() else range
        val totalRatio = order.sumOf { ratio(it).toDouble() }.toFloat()
        val h = min(height, width / totalRatio)
        val w = h * totalRatio
        val left = (width - w) / 2
        var x = 0f
        val slots = order.map {
            val pageWidth = h * ratio(it)
            val slot = Slot(it, left + x, (height - h) / 2, pageWidth, h, Bend(x / w, pageWidth / w))
            x += pageWidth
            slot
        }
        return Layout(Position(if (page in range) page else range.first), slots)
    }

    private fun strip(page: Int, fraction: Float, width: Float, height: Float, delta: Float): Layout {
        fun pageHeight(index: Int) = width / ratio(index)
        var first = page
        var offset = fraction * pageHeight(first) + delta
        while (offset < 0 && first > 0) offset += pageHeight(--first)
        while (first < count - 1 && offset >= pageHeight(first)) offset -= pageHeight(first++)
        offset = offset.coerceAtLeast(0f)

        // Clamp at the last bottom edge. A short last page shares its viewport with its predecessor.
        val sag = width * .014f
        val visibleHeight = (height - sag).coerceAtLeast(1f)
        var available = pageHeight(first)
        var last = first
        while (available - offset < height && last < count - 1) available += pageHeight(++last)
        if (available - offset < visibleHeight) {
            offset = available - visibleHeight
            while (offset < 0 && first > 0) offset += pageHeight(--first)
            offset = offset.coerceAtLeast(0f)
        }
        val slots = mutableListOf<Slot>()
        var y = -offset
        // Keep the curved trailing edge of the preceding page when crossing a seam.
        if (first > 0 && offset < sag) {
            val h = pageHeight(first - 1)
            slots += Slot(first - 1, 0f, y - h, width, h, Bend(stripExtra = sag / h))
        }
        for (index in first..last) {
            val h = pageHeight(index)
            slots += Slot(index, 0f, y, width, h, Bend(stripExtra = sag / h))
            y += h
        }
        // At the end, anchor progress and bookmarks to the last page even if the preceding
        // page fills part of the screen. Its signed offset also preserves reverse scrolling.
        val anchor = if (last == count - 1 && last > first && y <= visibleHeight + .01f &&
            (first > 0 || offset > 0f || page == last)) {
            val lastSlot = slots.last()
            Position(last, -lastSlot.top / lastSlot.height)
        } else {
            Position(first, offset / pageHeight(first))
        }
        return Layout(anchor, slots)
    }
}

internal fun Region.contains(p: Point) = p.x in left..right && p.y in top..bottom
