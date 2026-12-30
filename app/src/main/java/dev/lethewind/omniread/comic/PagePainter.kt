package dev.lethewind.omniread.comic

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.icu.text.BreakIterator
import android.text.Layout.Alignment
import android.text.StaticLayout
import android.text.TextPaint
import dev.lethewind.omniread.Region
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object PagePainter {
    private val full = Region(0f, 0f, 1f, 1f)

    fun render(
        source: Bitmap,
        bend: Bend,
        patches: List<Patch>,
        vertical: Boolean,
        curvedOriginal: Bitmap? = null,
        spatial: Boolean = false,
        /** Throws to abandon the page between two balloons. */
        proceed: () -> Unit = {},
    ): Bitmap {
        val width = source.width
        val height = source.height
        val outHeight = (height * (1 + bend.stripExtra)).roundToInt()
        val result = if (curvedOriginal == null) {
            Bitmap.createBitmap(width, outHeight, Bitmap.Config.ARGB_8888)
        } else {
            checkNotNull(curvedOriginal.copy(Bitmap.Config.ARGB_8888, true))
        }
        val canvas = Canvas(result)
        val filter = Paint(Paint.FILTER_BITMAP_FLAG)
        // Warp the source and each patch with the very same mapping used by hit testing.
        fun draw(bitmap: Bitmap, box: Region) {
            val columns = 40
            val rows = 12
            val mesh = FloatArray(2 * (columns + 1) * (rows + 1))
            var index = 0
            for (row in 0..rows) {
                val v = box.top + (box.bottom - box.top) * row / rows
                for (column in 0..columns) {
                    val u = box.left + (box.right - box.left) * column / columns
                    mesh[index++] = u * width
                    mesh[index++] = bend.project(u, v) * height
                }
            }
            canvas.drawBitmapMesh(bitmap, columns, rows, mesh, 0, null, 0, filter)
        }
        if (curvedOriginal == null) draw(source, full)
        for (patch in patches) {
            proceed()
            val box = patch.bubble.box
            val bitmap = lettering(source, box, patch.speech.zh, vertical, spatial)
            draw(bitmap, box)
            bitmap.recycle()
        }
        return result
    }

    // A quantized mode rejects sparse black ink and anti-aliased edges on tinted paper.
    internal fun paper(source: Bitmap, box: Region): Int {
        val rect = box.pixels(source)
        val bins = IntArray(4096)
        val shades = Array(3) { IntArray(256) }
        val stepX = max(1, rect.width() / 48)
        val stepY = max(1, rect.height() / 48)
        val dx = rect.width() / 9
        val dy = rect.height() / 9
        fun scan(use: (color: Int, bin: Int) -> Unit) {
            for (y in rect.top + dy until rect.bottom - dy step stepY) {
                for (x in rect.left + dx until rect.right - dx step stepX) {
                    val c = source.getPixel(x, y)
                    use(c, (c shr 12 and 0xf00) or (c shr 8 and 0xf0) or (c shr 4 and 15))
                }
            }
        }
        scan { _, bin -> bins[bin]++ }
        val paper = bins.indices.maxBy { bins[it] }
        if (bins[paper] == 0) return Color.WHITE
        // One bin spans sixteen shades. The exact one leaves no trace where lettering was lifted.
        scan { c, bin ->
            if (bin == paper) {
                shades[0][Color.red(c)]++
                shades[1][Color.green(c)]++
                shades[2][Color.blue(c)]++
            }
        }
        val (red, green, blue) = shades.map { shade -> shade.indices.maxBy { shade[it] } }
        return Color.rgb(red, green, blue)
    }

    internal class Cleaned(
        val image: Bitmap,
        val oval: Boolean,
        val native: Boolean = false,
        /** The cleaned area runs along the edge of its box instead of ending at an outline. */
        val spills: Boolean = false,
    )

    /** Darker paper makes the kernel paint over balloon outlines. */
    private const val NATIVE_PAPER = 115

    /** The balloon without its lettering, or null when the box needs an opaque slip. */
    internal fun lift(source: Bitmap, box: Region, paper: Int, spatial: Boolean): Cleaned? {
        val native = if (spatial && luminance(paper) >= NATIVE_PAPER) SpatialCore.clean(source, box.pixels(source)) else null
        if (native != null && !native.spills) return native
        val legacy = clean(source, box, paper)
        // An area without an outline is only repaired if the Kotlin cleaner agrees it is a balloon.
        return if (native != null && legacy != null) native else legacy
    }

    /**
     * Lifts enclosed ink off the balloon and leaves its outline and paper grain alone.
     * Returns null when the box is not a clean balloon, such as a hand-drawn box over artwork.
     */
    private fun clean(source: Bitmap, box: Region, paper: Int): Cleaned? {
        val rect = box.pixels(source)
        val w = rect.width()
        val h = rect.height()
        if (w < 8 || h < 8) return null
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, rect.left, rect.top, w, h)
        fun far(a: Int, b: Int, shift: Int) = abs((a shr shift and 255) - (b shr shift and 255)) > 28
        // 0 paper, 1 unvisited ink, 2 outline or artwork, 3 enclosed lettering
        val kind = ByteArray(w * h) {
            val color = pixels[it]
            if (far(color, paper, 16) || far(color, paper, 8) || far(color, paper, 0)) 1 else 0
        }
        val queue = IntArray(w * h)
        /** Collects a connected area from [seeds] into the queue and returns its size. */
        fun flood(seeds: IntProgression, accept: (Int) -> Boolean): Int {
            var tail = 0
            var head = 0
            fun visit(index: Int) {
                if (accept(index)) queue[tail++] = index
            }
            for (seed in seeds) visit(seed)
            while (head < tail) {
                val index = queue[head++]
                val x = index % w
                if (x > 0) visit(index - 1)
                if (x + 1 < w) visit(index + 1)
                if (index >= w) visit(index - w)
                if (index + w < w * h) visit(index + w)
            }
            return tail
        }

        // The largest connected area of paper is the balloon. Everything it says stands on it.
        val seen = BooleanArray(w * h)
        fun fresh(index: Int) = !seen[index].also { seen[index] = true }
        var balloon = intArrayOf()
        for (seed in kind.indices) {
            if (seen[seed] || kind[seed] != 0.toByte()) continue
            val size = flood(seed..seed) { kind[it] == 0.toByte() && fresh(it) }
            if (size > balloon.size) balloon = queue.copyOf(size)
        }
        // Whatever connects to the edge of the box without crossing that paper is outline or artwork.
        seen.fill(false)
        for (index in balloon) seen[index] = true
        for (side in listOf(0 until w, (h - 1) * w until h * w, 0 until h * w step w, w - 1 until h * w step w)) {
            val size = flood(side, ::fresh)
            for (at in 0 until size) if (kind[queue[at]] == 1.toByte()) kind[queue[at]] = 2
        }
        for (seed in kind.indices) {
            if (kind[seed] != 1.toByte()) continue
            val size = flood(seed..seed) { (kind[it] == 1.toByte()).also { ink -> if (ink) kind[it] = 3 } }
            var left = w
            var right = 0
            var top = h
            var bottom = 0
            for (at in 0 until size) {
                val x = queue[at] % w
                val y = queue[at] / w
                left = min(left, x)
                right = max(right, x)
                top = min(top, y)
                bottom = max(bottom, y)
            }
            // A loose box can hold the whole outline with paper on both sides.
            if (right - left > w * .7f && bottom - top > h * .7f) for (at in 0 until size) kind[queue[at]] = 2
        }
        var outside = 0
        var core = 0
        for (y in 0 until h) for (x in 0 until w) if (kind[y * w + x] == 2.toByte()) {
            outside++
            if (x in w / 5..w * 4 / 5 && y in h / 5..h * 4 / 5) core++
        }
        if (outside > w * h * .42f || core > w * h * .36f * .05f) return null

        val result = IntArray(w * h)
        val reach = max(2, min(w, h) / 36)
        for (index in kind.indices) {
            if (kind[index] != 3.toByte()) continue
            val x = index % w
            val y = index / w
            // Soft glyph edges fall within the paper tolerance, so cover a narrow rim as well.
            for (v in max(0, y - reach)..min(h - 1, y + reach)) for (u in max(0, x - reach)..min(w - 1, x + reach)) {
                if (kind[v * w + u] != 2.toByte()) result[v * w + u] = paper
            }
        }
        val dx = (w * .07f).toInt()
        val dy = (h * .07f).toInt()
        val corners = listOf(dy * w + dx, dy * w + w - 1 - dx, (h - 1 - dy) * w + dx, (h - 1 - dy) * w + w - 1 - dx)
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        image.setPixels(result, 0, w, 0, 0, w, h)
        return Cleaned(image, corners.count { kind[it] == 2.toByte() } >= 2)
    }

    /** An opaque slip of paper whose shadow stays inside the selected box. */
    private fun slip(w: Int, h: Int, paper: Int): Bitmap {
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val edge = min(w, h)
        val inset = edge * .045f
        val radius = edge * .16f
        val card = RectF(inset, inset * .7f, w - inset, h - inset * 1.3f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val canvas = Canvas(image)
        if (inset >= 1f) {
            paint.color = 0x59000000
            paint.maskFilter = BlurMaskFilter(inset * .6f, BlurMaskFilter.Blur.NORMAL)
            canvas.drawRoundRect(card.left, card.top + inset * .4f, card.right, card.bottom + inset * .4f, radius, radius, paint)
            paint.maskFilter = null
        }
        paint.color = paper
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(1f, edge * .008f)
        paint.color = 0x24000000
        canvas.drawRoundRect(card, radius, radius, paint)
        return image
    }

    private fun lettering(source: Bitmap, box: Region, text: String, vertical: Boolean, spatial: Boolean): Bitmap {
        val rect = box.pixels(source)
        val w = rect.width().coerceAtLeast(1)
        val h = rect.height().coerceAtLeast(1)
        val paper = paper(source, box)
        val cleaned = lift(source, box, paper, spatial)
        val image = cleaned?.image ?: slip(w, h, paper)
        val canvas = Canvas(image)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
        paint.color = if (luminance(paper) >= 148) Color.rgb(26, 26, 31) else Color.WHITE
        val oval = cleaned?.oval == true
        val width = max(1, (w * if (oval) .74f else .84f).roundToInt())
        val height = max(1, (h * if (oval) .68f else .78f).roundToInt())
        // Lettering keeps one voice across a page instead of filling every balloon to the edge.
        val largest = max(source.height, source.width) * .034f
        if (vertical) {
            val glyphs = text.filterNot(Char::isWhitespace).map { VERTICAL_FORMS[it] ?: it }
                .joinToString("").codePoints().toArray()
            if (glyphs.isEmpty()) return image
            fun columns(rows: Int) = (glyphs.size + rows - 1) / rows
            fun step(rows: Int) = min(min(height.toFloat() / rows, width / (columns(rows) * COLUMN)), largest * 1.1f)
            val rows = (1..glyphs.size).maxBy(::step)
            val step = step(rows)
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = step * .91f
            val baseline = (h - step * (rows - 1)) / 2 - (paint.ascent() + paint.descent()) / 2
            for ((index, code) in glyphs.withIndex()) {
                val x = (w + step * COLUMN * (columns(rows) - 1)) / 2 - index / rows * step * COLUMN
                canvas.drawText(String(Character.toChars(code)), x, baseline + index % rows * step, paint)
            }
        } else {
            fun lines(content: String, size: Int): StaticLayout {
                paint.textSize = size.toFloat()
                return StaticLayout.Builder.obtain(content, 0, content.length, paint, width)
                    .setAlignment(Alignment.ALIGN_CENTER)
                    .setBreakStrategy(LineBreaker.BREAK_STRATEGY_BALANCED)
                    .setLineSpacing(0f, 1.12f)
                    .setIncludePad(false)
                    .build()
            }
            /** Zero if [arrange] cannot place the text at any size. */
            fun fit(arrange: (Int) -> String?): Int {
                var low = 0
                var high = min(min(height, width), largest.toInt()).coerceAtLeast(1)
                while (low < high) {
                    val size = (low + high + 1) / 2
                    val layout = arrange(size)?.let { lines(it, size) }
                    if (layout != null && layout.height <= height && (0 until layout.lineCount).all { layout.getLineWidth(it) <= width }) {
                        low = size
                    } else {
                        high = size - 1
                    }
                }
                return low
            }
            // Whole words and natural pauses read better than an even split, if they cost little size.
            val words = words(text)
            val plain = fit { text }.coerceAtLeast(1)
            fun flow(size: Int, strict: Boolean): String? {
                // Chinese glyphs come from a fallback font with taller lines, so measure a real pair.
                val single = lines("国", size).height
                val pitch = (lines("国\n国", size).height - single).coerceAtLeast(1)
                val rows = 1 + (height - single) / pitch
                return phrases(words, paint, width.toFloat(), rows, strict)
            }
            val natural = listOf(true, false).firstNotNullOfOrNull { strict ->
                val size = fit { flow(it, strict) }
                if (size > 0 && size >= plain * .7f) flow(size, strict)?.let { it to size } else null
            }
            // The builder shares this paint, so lay out the chosen text last.
            val layout = natural?.let { (content, size) -> lines(content, size) } ?: lines(text, plain)
            canvas.translate((w - width) / 2f, (h - layout.height) / 2f)
            layout.draw(canvas)
        }
        return image
    }

    /** Balances at most [rows] lines over whole words. Null if the words do not fit. */
    internal fun phrases(words: List<String>, paint: TextPaint, width: Float, rows: Int, strict: Boolean): String? {
        if (words.size < 2 || rows < 1) return null
        val sizes = words.map { paint.measureText(it) }
        // The best layout of the first [end] words in exactly [row] lines, and where its last line starts.
        val cost = Array(rows + 1) { FloatArray(words.size + 1) { Float.MAX_VALUE } }
        val from = Array(rows + 1) { IntArray(words.size + 1) }
        cost[0][0] = 0f
        for (row in 1..rows) for (end in 1..words.size) {
            val pause = end == words.size || words[end - 1].last() in PAUSES
            if (strict && !pause) {
                // The dictionary splits rare compounds. A lone character after a break is usually their tail.
                val core = words[end].trimEnd { !it.isLetterOrDigit() }
                val next = if (core.takeLast(1) in PARTICLES) core.dropLast(1) else core
                if (next.length == 1 && next !in OPENERS) continue
                // Nor does a word that leads into the next one belong at the end of a line.
                if (words[end - 1] in OPENERS) continue
            }
            var line = 0f
            for (start in end - 1 downTo 0) {
                line += sizes[start]
                if (line > width) break
                if (cost[row - 1][start] == Float.MAX_VALUE) continue
                val slack = (width - line) / width
                // An oval is narrow at the top, so a short first line looks right.
                val weight = if (start == 0) .3f else 1f
                val total = cost[row - 1][start] + weight * slack * slack + if (pause) 0f else .12f
                if (total < cost[row][end]) {
                    cost[row][end] = total
                    from[row][end] = start
                }
            }
        }
        var row = (1..rows).minBy { cost[it].last() }
        if (cost[row].last() == Float.MAX_VALUE) return null
        val lines = ArrayDeque<String>()
        var end = words.size
        while (end > 0) {
            val start = from[row--][end]
            lines.addFirst(words.subList(start, end).joinToString("").trim())
            end = start
        }
        return lines.joinToString("\n")
    }

    /** Dictionary words with the punctuation that belongs to them. */
    internal fun words(text: String): List<String> {
        // Keep the breaks of an author who typed them.
        if ('\n' in text) return emptyList()
        val breaks = BreakIterator.getWordInstance(Locale.CHINA).apply { setText(text) }
        val words = mutableListOf<String>()
        var start = breaks.first()
        while (true) {
            val end = breaks.next()
            if (end == BreakIterator.DONE) return words
            val part = text.substring(start, end)
            start = end
            val attached = words.isNotEmpty() && part.none(Char::isLetterOrDigit) || words.size == 1 && words[0].none(Char::isLetterOrDigit)
            // A particle never opens a line.
            if (attached || words.isNotEmpty() && part in PARTICLES) words[words.lastIndex] += part else words += part
        }
    }

    private operator fun ClosedFloatingPointRange<Float>.contains(value: Int) = value.toFloat() in this

    private const val PAUSES = "，。！？…、；：,.!?;:"
    private val PARTICLES = setOf("的", "了", "着", "呢", "吧", "吗", "啊", "里", "去", "地", "得")
    private val OPENERS = "正都会在也就有和比还不要我你他她它这那把被从向对与而但才又再想能可请".map { it.toString() }.toSet()
    private const val COLUMN = 1.16f
    private val VERTICAL_FORMS = mapOf(
        '，' to '︐', '、' to '︑', '。' to '︒', '：' to '︓', '；' to '︔', '！' to '︕', '？' to '︖', '…' to '︙',
        '—' to '︱', 'ー' to '︱', '（' to '︵', '）' to '︶', '「' to '﹁', '」' to '﹂', '『' to '﹃', '』' to '﹄',
    )
}
