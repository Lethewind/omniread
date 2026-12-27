package dev.lethewind.omniread.comic

import android.graphics.Bitmap
import android.util.LruCache
import dev.lethewind.omniread.ComicPages
import dev.lethewind.omniread.Region
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class PaintedPage(val slot: Slot, val image: Bitmap, val drawing: Slot = slot)
internal data class Frame(
    val position: Position,
    val total: Int,
    val pages: List<PaintedPage>,
    val script: Map<Bubble, Speech>,
    val width: Int = 0,
    val height: Int = 0,
)

/** A high-resolution band for a long strip. Hit tests and persisted captions stay page-relative. */
private data class Band(val top: Int, val bottom: Int, val height: Int) {
    val start = top.toFloat() / height
    val end = bottom.toFloat() / height
    private val span = end - start

    fun drawing(slot: Slot) = slot.copy(
        top = slot.top + slot.height * start,
        height = slot.height * span,
        bend = slot.bend.copy(stripExtra = slot.bend.stripExtra / span),
    )

    fun local(box: Region) = box.copy(
        top = ((box.top - start) / span).coerceAtLeast(0f),
        bottom = ((box.bottom - start) / span).coerceAtMost(1f),
    )

    fun original(box: Region) = box.copy(
        top = start + box.top * span,
        bottom = (start + box.bottom * span).coerceAtMost(1f),
    )
}

internal class ComicImages(
    private val pages: ComicPages,
    private val sample: Boolean,
    private val readScript: () -> String,
) {
    private data class Edition(
        val page: Int,
        val bend: Bend? = null,
        val patches: List<Patch> = emptyList(),
        val vertical: Boolean = false,
        val band: Band? = null,
    )

    private val bitmaps = object : LruCache<Edition, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: Edition, value: Bitmap) = value.allocationByteCount
    }
    private val detections = LruCache<Edition, List<Region>>(24)
    private val script by lazy { sampleScript(sample, readScript) }
    private val layout by lazy {
        ComicLayout(pages.count) { page ->
            checkReading()
            val size = pages.size(page)
            size.width.toFloat() / size.height
        }
    }
    private val mutex = Mutex()
    @Volatile private var closed = false
    // The mutex owns this job. A jump through many spreads can stop between metadata reads.
    private var reading: Job? = null

    private fun checkReading() {
        if (closed) throw CancellationException()
        reading?.ensureActive()
    }

    private suspend fun <T> access(action: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            reading = currentCoroutineContext().job
            try {
                checkReading()
                action()
            } finally {
                reading = null
            }
        }
    }

    private fun source(page: Int): Bitmap {
        val key = Edition(page)
        bitmaps.get(key)?.let { return it }
        val decoded = pages.decode(page, 2560)
        val image = if (decoded.config == Bitmap.Config.HARDWARE) {
            checkNotNull(decoded.copy(Bitmap.Config.ARGB_8888, false))
        } else decoded
        bitmaps.put(key, image)
        return image
    }

    private fun band(page: Int, from: Float, to: Float): Band? {
        val size = pages.size(page)
        if (size.height <= 2560 || size.height / 2 <= size.width) return null
        // Quantize to half-width steps to reuse the bitmap across consecutive drag events.
        val step = (size.width / 2).coerceAtLeast(1)
        val top = floor(from * size.height / step) * step
        val bottom = ceil(to * size.height / step) * step
        val start = top.toInt().coerceIn(0, size.height - 1)
        return Band(start, bottom.toInt().coerceIn(start + 1, size.height), size.height)
    }

    private fun decode(page: Int, band: Band): Bitmap? {
        val key = Edition(page, band = band)
        bitmaps.get(key)?.let { return it }
        val image = pages.decodeBand(page, band.top, band.bottom) ?: return null
        bitmaps.put(key, image)
        return image
    }

    private fun paintStrip(slot: Slot, height: Int, patches: List<Patch>, vertical: Boolean): PaintedPage? {
        val from = -slot.top / slot.height - slot.bend.stripExtra
        val to = (height - slot.top) / slot.height
        val visible = patches.filter { it.bubble.box.top < to && it.bubble.box.bottom > from }
        val band = band(
            slot.page,
            minOf(from, visible.minOfOrNull { it.bubble.box.top } ?: from),
            maxOf(to, visible.maxOfOrNull { it.bubble.box.bottom } ?: to),
        ) ?: return null
        val drawing = band.drawing(slot)
        val key = Edition(slot.page, drawing.bend, visible, vertical && visible.isNotEmpty(), band)
        val image = bitmaps.get(key) ?: run {
            val source = decode(slot.page, band) ?: return null
            val local = visible.map {
                Patch(Bubble(slot.page, band.local(it.bubble.box)), it.speech)
            }
            PagePainter.render(source, drawing.bend, local, vertical).also { bitmaps.put(key, it) }
        }
        return PaintedPage(slot, image, drawing)
    }

    suspend fun frame(
        position: Position,
        options: Options,
        width: Int,
        height: Int,
        turns: Int,
        scroll: Float,
        patches: List<Patch>,
        vertical: Boolean,
    ): Frame = access {
        // A strip across the whole two-metre screen would need constant head movement.
        val column = if (options.mode == ReadingMode.STRIP) minOf(width.toFloat(), height * .95f) else width.toFloat()
        val plan = layout.arrange(position, options, column, height.toFloat(), turns, scroll)
        val painted = plan.slots.map { placed ->
            val slot = placed.copy(left = placed.left + (width - column) / 2)
            checkReading()
            val onPage = patches.filter { it.bubble.page == slot.page }
            if (options.mode == ReadingMode.STRIP) {
                paintStrip(slot, height, onPage, vertical)?.let { return@map it }
            }
            val key = Edition(slot.page, slot.bend, onPage, vertical && onPage.isNotEmpty())
            val image = bitmaps.get(key) ?: run {
                val original = bitmaps.get(Edition(slot.page, slot.bend))
                val decoded = source(slot.page)
                checkReading()
                PagePainter.render(decoded, slot.bend, onPage, vertical, original).also { bitmaps.put(key, it) }
            }
            PaintedPage(slot, image)
        }
        Frame(plan.position, layout.count, painted, script, width, height)
    }

    suspend fun detect(page: Int, point: Point): Region? = access {
        val size = pages.size(page)
        val radius = .5f * size.width / size.height
        val band = band(page, point.y - radius, point.y + radius)
        val key = Edition(page, band = band)
        val boxes = detections.get(key) ?: run {
            val part = band?.let { decode(page, it) }
            val found = if (band != null && part != null) {
                BrightBubbles.detect(part).map(band::original)
            } else BrightBubbles.detect(source(page))
            detections.put(key, found)
            found
        }
        boxes.firstOrNull { it.contains(point) }?.let { return@access it }
        val part = band?.let { decode(page, it) }
        if (part != null) {
            val local = point.copy(y = (point.y - band.start) / (band.end - band.start))
            BrightBubbles.around(part, local)?.let(band::original)
        } else BrightBubbles.around(source(page), point)
    }

    suspend fun crop(bubble: Bubble): Bitmap = access {
        val band = band(bubble.page, bubble.box.top, bubble.box.bottom)
        if (band != null) {
            decode(bubble.page, band)?.let { return@access it.crop(band.local(bubble.box)) }
        }
        source(bubble.page).crop(bubble.box)
    }

    // The host cancels its own scope on close. Queue disposal independently behind any active decode.
    fun close() {
        if (closed) return
        closed = true
        CoroutineScope(Dispatchers.IO).launch {
            mutex.withLock {
                bitmaps.evictAll()
                detections.evictAll()
                runCatching { pages.close() }
            }
        }
    }
}
