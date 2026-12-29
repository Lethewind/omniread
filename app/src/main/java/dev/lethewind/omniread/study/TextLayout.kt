package dev.lethewind.omniread.study

import dev.lethewind.omniread.Region
import kotlin.math.max
import kotlin.math.min

/** One printed line in page points. [text] is null when the platform gives its box but not its words. */
internal data class TextLine(val box: PageBox, val text: String? = null)

/** Distances are in points, everything else is a fraction. */
internal data class SelectionRules(
    /** Share of a line's area that a frame must cover. It bounds each axis at the same value or higher. */
    val minCoverage: Float = 0.65f,
    /** Keeps thin lines such as footnotes, where a tiny slip already costs a third of the height. */
    val edgeSlack: Float = 2f,
    /** Share of a column's width that a frame must cover to claim it next to the main column. */
    val columnShare: Float = 0.5f,
    /** Running headers, footers and page numbers live in this strip at the top and bottom. */
    val marginBand: Float = 0.08f,
) {
    init {
        require(minCoverage > 0 && minCoverage <= 1 && edgeSlack >= 0)
        require(columnShare > 0 && columnShare <= 1 && marginBand >= 0 && marginBand < 0.5f)
    }
}

private val PageBox.width get() = right - left
private val PageBox.height get() = bottom - top
private val pageNumber = Regex(
    """[\s\-–—·|]*(?:(?:page|p\.?)\s*)?(?:第\s*)?(?:\d{1,4}|[ivxlc]{1,7})(?:\s*页)?(?:\s*(?:/|of)\s*\d{1,4})?[\s\-–—·|]*""",
    RegexOption.IGNORE_CASE,
)

/** Finds the gutter of a two-column page and decides which lines belong to a framed region. */
internal class TextLayout(
    private val page: PageSize,
    lines: List<TextLine>,
    private val rules: SelectionRules = SelectionRules(),
) {
    private enum class Side { LEFT, RIGHT, ACROSS }

    private val lines = lines.filter { it.box.width > 0 && it.box.height > 0 }
    private val lineHeight = median(this.lines.map { it.box.height })
    private val marginalia = marginalia()

    /** Middle of the gap between two columns, or null on a page with a single column. */
    val gutter: Float? = findGutter(this.lines.filterNot { it in marginalia }.map { it.box })

    private fun median(values: List<Float>) = if (values.isEmpty()) 0f else values.sorted()[values.size / 2]

    private fun findGutter(boxes: List<PageBox>): Float? {
        val from = (page.width * 0.3f).toInt()
        val to = (page.width * 0.7f).toInt()
        val crossing = IntArray(to - from + 1) { step ->
            val x = (from + step).toFloat()
            val left = boxes.count { it.right <= x }
            val right = boxes.count { it.left >= x }
            if (left < MIN_LINES || right < MIN_LINES) Int.MAX_VALUE else boxes.size - left - right
        }
        val fewest = crossing.min()
        if (fewest == Int.MAX_VALUE) return null
        // One overfull line must not narrow the gap to nothing.
        val limit = fewest + max(1, boxes.size / 20)
        var best = IntRange.EMPTY
        var start = 0
        for (step in 0..crossing.size) {
            if (step < crossing.size && crossing[step] <= limit) continue
            if (step - 1 - start > best.last - best.first) best = start until step
            start = step + 1
        }
        if (best.last - best.first < MIN_GUTTER) return null
        val x = from + (best.first + best.last) / 2f
        val left = boxes.filter { side(it, x) == Side.LEFT }
        val right = boxes.filter { side(it, x) == Side.RIGHT }
        if (left.size < MIN_LINES || right.size < MIN_LINES || boxes.size > 2 * (left.size + right.size)) return null
        // Cells of a table also line up, but prose fills its column.
        val narrow = page.width * 0.18f
        if (median(left.map { it.width }) < narrow || median(right.map { it.width }) < narrow) return null
        val top = right.minOf { it.top }
        val bottom = right.maxOf { it.bottom }
        return x.takeIf { left.count { it.bottom > top && it.top < bottom } >= MIN_LINES }
    }

    private fun side(box: PageBox, x: Float?): Side {
        if (x == null) return Side.ACROSS
        val share = (min(box.right, x) - box.left) / box.width
        return if (share >= 0.9f) Side.LEFT else if (share <= 0.1f) Side.RIGHT else Side.ACROSS
    }

    private fun rows(lines: List<TextLine>): List<List<TextLine>> {
        val rows = mutableListOf<MutableList<TextLine>>()
        for (line in lines.sortedBy { it.box.top }) {
            val row = rows.lastOrNull()?.takeIf { row -> row.any { sameRow(it.box, line.box) } }
            if (row == null) rows += mutableListOf(line) else row += line
        }
        return rows.map { row -> row.sortedBy { it.box.left } }
    }

    private fun sameRow(a: PageBox, b: PageBox): Boolean {
        val small = min(a.height, b.height)
        // A rotated stamp in the margin touches every row of the page.
        return max(a.height, b.height) <= small * 3 && min(a.bottom, b.bottom) - max(a.top, b.top) >= small / 2
    }

    private fun marginalia(): Set<TextLine> {
        val rows = rows(lines)
        val height = page.height.toFloat()
        return edge(rows, { it.top }, { it.bottom }) +
            edge(rows, { height - it.bottom }, { height - it.top })
    }

    /** [near] and [far] measure from the edge of the page towards its middle. */
    private fun edge(rows: List<List<TextLine>>, near: (PageBox) -> Float, far: (PageBox) -> Float): Set<TextLine> {
        val band = page.height * rules.marginBand
        val ordered = rows.sortedBy { row -> row.minOf { near(it.box) } }
        val candidates = ordered.takeWhile { row ->
            row.all { far(it.box) <= band && it.box.height <= lineHeight * 1.5f }
        }
        var isolated = 0
        for (index in 0 until min(2, candidates.size)) {
            val next = ordered.getOrNull(index + 1) ?: break
            val gap = next.minOf { near(it.box) } - candidates[index].maxOf { far(it.box) }
            if (gap >= lineHeight * 1.2f) isolated = index + 1
        }
        val numbers = candidates.filter { row ->
            row.all { it.text != null } && pageNumber.matches(row.joinToString(" ") { it.text.orEmpty() })
        }
        return (candidates.take(isolated) + numbers).flatten().toSet()
    }

    private fun covers(area: PageBox, box: PageBox): Boolean {
        val width = min(area.right, box.right) - max(area.left, box.left)
        val height = min(area.bottom, box.bottom) - max(area.top, box.top)
        if (width <= 0 || height <= 0) return false
        if (width * height / (box.width * box.height) >= rules.minCoverage - 0.0001f) return true
        val slack = rules.edgeSlack
        return box.left >= area.left - slack && box.right <= area.right + slack &&
            box.top >= area.top - slack && box.bottom <= area.bottom + slack &&
            (box.left + box.right) / 2 in area.left..area.right && (box.top + box.bottom) / 2 in area.top..area.bottom
    }

    /** A frame belongs to the column it covers most. The other one needs a clear share of its own. */
    private fun claimed(area: PageBox): Set<Side> {
        fun share(side: Side): Float {
            val boxes = lines.filter { it !in marginalia && side(it.box, gutter) == side }.map { it.box }
            if (boxes.isEmpty()) return 0f
            val left = boxes.minOf { it.left }
            val right = boxes.maxOf { it.right }
            return (min(area.right, right) - max(area.left, left)).coerceAtLeast(0f) / (right - left)
        }
        val left = share(Side.LEFT)
        val right = share(Side.RIGHT)
        if (min(left, right) >= rules.columnShare) return setOf(Side.LEFT, Side.RIGHT)
        return setOf(if (left >= right) Side.LEFT else Side.RIGHT)
    }

    /** Printed rows inside [region] in reading order: down one column, then down the next. */
    fun select(region: Region): List<List<TextLine>> {
        val area = PageBox(
            region.left * page.width, region.top * page.height,
            region.right * page.width, region.bottom * page.height,
        )
        val framed = lines.filter { covers(area, it.box) }
        // A frame around nothing but the header is deliberate.
        val body = framed.filterNot { it in marginalia }
        if (body.isEmpty()) return rows(framed)
        if (gutter == null) return rows(body)
        val columns = claimed(area)
        val kept = body.groupBy { side(it.box, gutter) }
        fun column(side: Side) = if (side in columns) kept[side].orEmpty() else emptyList()
        // Titles and wide figures cut the page into bands. Each band is read column by column.
        val across = rows(kept[Side.ACROSS].orEmpty())
        val cuts = across.map { row -> row.minOf { it.box.top } } + Float.MAX_VALUE
        var from = -Float.MAX_VALUE
        return buildList {
            for ((index, to) in cuts.withIndex()) {
                for (side in listOf(Side.LEFT, Side.RIGHT)) {
                    addAll(rows(column(side).filter { (it.box.top + it.box.bottom) / 2 in from..<to }))
                }
                across.getOrNull(index)?.let(::add)
                from = to
            }
        }
    }

    private companion object {
        const val MIN_LINES = 3
        const val MIN_GUTTER = 5
    }
}
