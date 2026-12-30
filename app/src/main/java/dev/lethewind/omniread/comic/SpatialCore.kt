package dev.lethewind.omniread.comic

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Process
import dev.lethewind.omniread.Region
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Optional native balloon segmentation and screentone repair. Nothing here is loaded until the reader
 * asks for it, and every failure returns null so the caller continues with the Kotlin pipeline.
 */
internal object SpatialCore {
    private const val MIN_SIDE = 8
    private const val MAX_SIDE = 32767
    private const val PRIORITY = Process.THREAD_PRIORITY_BACKGROUND / 2
    const val MAX_DETECT_PIXELS = 8_000_000
    /** Cleaning peaks at roughly 60 to 80 MiB per megapixel. */
    const val MAX_CLEAN_PIXELS = 4_000_000

    /** Replaced by host tests, which load a Linux build or simulate a missing library. */
    @Volatile var loader: () -> Unit = { System.loadLibrary("omniink_spatialcore") }
    private var loaded: Boolean? = null

    val available: Boolean
        @Synchronized get() = loaded ?: runCatching { loader() }.isSuccess.also { loaded = it }

    @Synchronized fun reset() {
        loaded = null
    }

    // One calling thread keeps a single set of caller-side scratch buffers, freed when it retires. The
    // kernel's own three pool threads keep theirs for the life of the process (measured: tens of MiB
    // for ordinary pages, about 170 MiB after an 8 MP one).
    private val worker = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread({
            // The kernel's pool threads inherit this. Drawing and decoding come first, but the value stays
            // above the background group, which would confine a tap on a balloon to the slowest cores.
            runCatching { Process.setThreadPriority(PRIORITY) }
            task.run()
        }, "spatial-core").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    internal fun <T> guarded(action: () -> T?): T? =
        if (!available) null else runCatching { worker.submit(Callable(action)).get() }.getOrNull()

    private fun fits(width: Int, height: Int, limit: Int) =
        width in MIN_SIDE..MAX_SIDE && height in MIN_SIDE..MAX_SIDE && width.toLong() * height <= limit

    private fun overlap(a: Region, b: Region): Float {
        val both = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0f) *
            (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0f)
        val union = (a.right - a.left) * (a.bottom - a.top) + (b.right - b.left) * (b.bottom - b.top) - both
        return if (union > 0f) both / union else 0f
    }

    /**
     * The kernel box for a tap. Where the Kotlin detector already has a balloon there, only a kernel box
     * describing that same balloon may replace it, so small boxes found in artwork cannot take the tap.
     */
    fun pick(kernel: List<Region>, kotlin: Region?, point: Point): Region? {
        val hits = kernel.filter { it.contains(point) }
        if (kotlin == null) return hits.firstOrNull()
        return hits.maxByOrNull { overlap(it, kotlin) }?.takeIf { overlap(it, kotlin) >= .5f } ?: kotlin
    }

    /** Balloon boxes in page coordinates, smallest first. Null when the caller should detect by itself. */
    fun detect(page: Bitmap): List<Region>? {
        val width = page.width
        val height = page.height
        if (!fits(width, height, MAX_DETECT_PIXELS)) return null
        return guarded {
            val pixels = IntArray(width * height)
            page.getPixels(pixels, 0, width, 0, 0, width, height)
            nativeDetect(pixels, width, height)?.let(::regions)
        }
    }

    internal fun regions(raw: FloatArray): List<Region> = (0 until raw.size / 4).mapNotNull {
        val (left, top, right, bottom) = FloatArray(4) { side -> raw[it * 4 + side].coerceIn(0f, 1f) }
        if (right > left && bottom > top) Region(left, top, right, bottom) else null
    }.sortedBy { (it.right - it.left) * (it.bottom - it.top) }

    /** The balloon in [rect] without its lettering, transparent outside it. */
    fun clean(page: Bitmap, rect: Rect): PagePainter.Cleaned? {
        val width = rect.width()
        val height = rect.height()
        if (!fits(width, height, MAX_CLEAN_PIXELS)) return null
        return guarded {
            val pixels = IntArray(width * height)
            page.getPixels(pixels, 0, width, rect.left, rect.top, width, height)
            val result = IntArray(width * height)
            val mask = ByteArray(width * height)
            if (nativeClean(pixels, width, height, result, mask) != 0) return@guarded null
            val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            image.setPixels(result, 0, width, 0, 0, width, height)
            // An oval balloon leaves the corners of its box outside the interior.
            val dx = (width * .07f).toInt()
            val dy = (height * .07f).toInt()
            val corners = listOf(
                dy * width + dx, dy * width + width - 1 - dx,
                (height - 1 - dy) * width + dx, (height - 1 - dy) * width + width - 1 - dx,
            )
            var edge = 0
            for (x in 0 until width) {
                if (mask[x] != 0.toByte()) edge++
                if (mask[(height - 1) * width + x] != 0.toByte()) edge++
            }
            for (y in 1 until height - 1) {
                if (mask[y * width] != 0.toByte()) edge++
                if (mask[y * width + width - 1] != 0.toByte()) edge++
            }
            PagePainter.Cleaned(
                image,
                oval = corners.count { mask[it] == 0.toByte() } >= 2,
                native = true,
                spills = edge > (width + height - 2) * 2 * .05f,
            )
        }
    }

    private external fun nativeDetect(pixels: IntArray, width: Int, height: Int): FloatArray?

    private external fun nativeClean(
        pixels: IntArray, width: Int, height: Int, outPixels: IntArray, outMask: ByteArray,
    ): Int
}
