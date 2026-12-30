package dev.lethewind.omniread.comic

import android.graphics.Bitmap
import android.os.Process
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
    /** Shows ordinary lettering where a refined version is still to be painted. */
    val rough: Boolean = false,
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
        /** Painted pages and detections differ by engine. Decoded pages do not. */
        val spatial: Boolean = false,
    )

    private val bitmaps = object : LruCache<Edition, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: Edition, value: Bitmap) = value.allocationByteCount
    }
    private val detections = LruCache<Edition, List<Region>>(24)
    private val spatialDetections = LruCache<Edition, List<Region>>(24)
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

    private fun source(page: Int, keep: Boolean = true): Bitmap {
        val key = Edition(page)
        bitmaps.get(key)?.let { return it }
        val decoded = pages.decode(page, 2560)
        val image = if (decoded.config == Bitmap.Config.HARDWARE) {
            checkNotNull(decoded.copy(Bitmap.Config.ARGB_8888, false))
        } else decoded
        if (keep) bitmaps.put(key, image)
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

    /** Either a cached image or everything needed to paint one without touching the archive again. */
    private class Painting(val slot: Slot, val drawing: Slot, val key: Edition, val ready: Bitmap?,
                           val render: (proceed: () -> Unit) -> Bitmap)

    private fun painting(slot: Slot, drawing: Slot, key: Edition, source: () -> Bitmap?): Painting? {
        bitmaps.get(key)?.let { ready -> return Painting(slot, drawing, key, ready) { ready } }
        val image = source() ?: return null
        val original = if (key.band == null) bitmaps.get(Edition(slot.page, slot.bend)) else null
        val local = key.band?.let { band ->
            key.patches.map { Patch(Bubble(slot.page, band.local(it.bubble.box)), it.speech) }
        } ?: key.patches
        return Painting(slot, drawing, key, null) { proceed ->
            PagePainter.render(image, drawing.bend, local, key.vertical, original, key.spatial, proceed)
        }
    }

    /** With [quick], a refined page that is not painted yet falls back to the ordinary lettering. */
    private fun prepare(
        slot: Slot, height: Int, mode: ReadingMode, patches: List<Patch>, vertical: Boolean,
        spatial: Boolean, quick: Boolean, keep: Boolean = true,
    ): Painting {
        fun choose(key: Edition) = if (quick && key.spatial && bitmaps.get(key) == null) key.copy(spatial = false) else key
        val onPage = patches.filter { it.bubble.page == slot.page }
        if (mode == ReadingMode.STRIP) {
            val from = -slot.top / slot.height - slot.bend.stripExtra
            val to = (height - slot.top) / slot.height
            val visible = onPage.filter { it.bubble.box.top < to && it.bubble.box.bottom > from }
            val band = band(
                slot.page,
                minOf(from, visible.minOfOrNull { it.bubble.box.top } ?: from),
                maxOf(to, visible.maxOfOrNull { it.bubble.box.bottom } ?: to),
            )
            if (band != null) {
                val drawing = band.drawing(slot)
                val key = choose(Edition(slot.page, drawing.bend, visible, vertical && visible.isNotEmpty(), band,
                    spatial && visible.isNotEmpty()))
                painting(slot, drawing, key) { decode(slot.page, band) }?.let { return it }
            }
        }
        val key = choose(Edition(slot.page, slot.bend, onPage, vertical && onPage.isNotEmpty(),
            spatial = spatial && onPage.isNotEmpty()))
        return checkNotNull(painting(slot, slot, key) { source(slot.page, keep) })
    }

    private fun plan(position: Position, options: Options, width: Int, height: Int, turns: Int, scroll: Float): Plan {
        // A strip across the whole two-metre screen would need constant head movement.
        val column = if (options.mode == ReadingMode.STRIP) minOf(width.toFloat(), height * .95f) else width.toFloat()
        val plan = layout.arrange(position, options, column, height.toFloat(), turns, scroll)
        return Plan(plan.position, plan.slots.map { it.copy(left = it.left + (width - column) / 2) })
    }

    private class Plan(val position: Position, val slots: List<Slot>)

    suspend fun frame(
        position: Position,
        options: Options,
        width: Int,
        height: Int,
        turns: Int,
        scroll: Float,
        patches: List<Patch>,
        vertical: Boolean,
        spatial: Boolean = false,
        quick: Boolean = false,
    ): Frame = access {
        val plan = plan(position, options, width, height, turns, scroll)
        // A missing library leaves nothing to refine, so do not paint the same page twice.
        val refine = spatial && SpatialCore.available
        var rough = false
        val painted = plan.slots.map { slot ->
            checkReading()
            val work = prepare(slot, height, options.mode, patches, vertical, refine, quick)
            checkReading()
            if (refine && work.key.patches.isNotEmpty() && !work.key.spatial) rough = true
            PaintedPage(slot, work.ready ?: work.render {}.also { bitmaps.put(work.key, it) }, work.drawing)
        }
        Frame(plan.position, layout.count, painted, script, width, height, rough)
    }

    /**
     * Paints refined pages into the cache, [turns] away from [position]. Only planning and decoding hold
     * the lock, so a page turn never waits for the native kernel. Cancellation stops between balloons.
     */
    suspend fun warm(
        position: Position, options: Options, width: Int, height: Int, turns: Int, patches: List<Patch>, vertical: Boolean,
    ) {
        val slots = access {
            val plan = plan(position, options, width, height, turns, 0f)
            if (turns != 0 && plan.position == position) emptyList() else plan.slots
        }
        for (slot in slots) {
            val work = access {
                // The decoded original stays out of the cache, where it would push out the visible page.
                prepare(slot, height, options.mode, patches, vertical, SpatialCore.available, quick = false, keep = false)
            }
            if (work.ready != null) continue
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext().job
                val thread = Process.myTid()
                val priority = Process.getThreadPriority(thread)
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                try {
                    val image = work.render { job.ensureActive() }
                    if (!closed) bitmaps.put(work.key, image)
                } finally {
                    // The dispatcher shares this thread with foreground work.
                    Process.setThreadPriority(thread, priority)
                }
            }
        }
    }

    suspend fun detect(page: Int, point: Point, spatial: Boolean = false): Region? = access {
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
        val kotlin = boxes.firstOrNull { it.contains(point) }
        if (spatial) {
            val found = spatialDetections.get(key) ?: run {
                val part = band?.let { decode(page, it) }
                val native = if (band != null && part != null) {
                    SpatialCore.detect(part)?.map(band::original)
                } else SpatialCore.detect(source(page))
                native?.also { spatialDetections.put(key, it) }
            }
            // A miss falls through to the Kotlin result.
            SpatialCore.pick(found.orEmpty(), kotlin, point)?.let { return@access it }
        }
        kotlin?.let { return@access it }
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
                spatialDetections.evictAll()
                runCatching { pages.close() }
            }
        }
    }
}
