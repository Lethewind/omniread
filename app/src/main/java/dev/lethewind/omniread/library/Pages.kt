package dev.lethewind.omniread.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Size
import dev.lethewind.omniread.ComicPages
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.roundToInt

private const val MAX_ENTRIES = 20_000
private const val MAX_EDGE = 4096
private const val MAX_DECODE_PIXELS = 16L * 1024 * 1024

internal fun File.header(): String {
    val header = ByteArray(5)
    inputStream().use { it.read(header) }
    return header.toString(Charsets.US_ASCII)
}

internal fun validateBook(file: File): Format {
    val header = file.header()
    // PDF validation shares the renderer used to build the index and cover before publication.
    if (header == "%PDF-") return Format.PDF
    val archive = header.startsWith("PK")
    if (!archive) require(file.length() <= MAX_IMAGE_BYTES) { "图片过大" }
    ComicFile.open(file, archive).use { it.validate() }
    return if (archive) Format.ARCHIVE else Format.IMAGE
}

internal fun <T> withPdf(file: File, read: (PdfRenderer) -> T): T {
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
        PdfRenderer(descriptor).use { renderer ->
            require(renderer.pageCount > 0) { "PDF 没有页面" }
            return read(renderer)
        }
    }
}

private fun fit(width: Int, height: Int, edge: Int): Size {
    val scale = edge.toDouble() / maxOf(width, height)
    return Size(
        (width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1),
    )
}

internal fun pdfCover(file: File, maxEdge: Int) = withPdf(file) { it.cover(maxEdge) }

internal fun PdfRenderer.cover(maxEdge: Int): Bitmap {
    require(maxEdge > 0)
    return openPage(0).use { page ->
        require(page.width > 0 && page.height > 0) { "无效的 PDF 页面" }
        val size = fit(page.width, page.height, maxEdge.coerceAtMost(MAX_EDGE))
        val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }
}

internal class ComicFile private constructor(
    private val file: File,
    private val zip: ZipFile?,
    private val pages: List<ZipEntry>,
) : ComicPages {
    companion object {
        fun open(file: File, archive: Boolean = file.header().startsWith("PK")): ComicFile {
            if (!archive) return ComicFile(file, null, emptyList())
            val zip = ZipFile(file)
            try {
                require(zip.size() <= MAX_ENTRIES) { "压缩包条目过多" }
                val pages = zip.entries().asSequence().filter { entry ->
                    !entry.isDirectory && entry.name.isImageName() &&
                        entry.name.split('/', '\\').none { it.isHiddenName() }
                }.sortedWith(compareBy(naturalOrder) { it.name }).toList()
                require(pages.isNotEmpty()) { "压缩包没有图片" }
                var bytes = 0L
                for (page in pages) {
                    require(page.size in 1..MAX_IMAGE_BYTES) { "图片为空或过大" }
                    bytes += page.size
                    require(bytes <= MAX_BOOK_BYTES) { "解压后文件过大" }
                }
                return ComicFile(file, zip, pages)
            } catch (error: Throwable) {
                zip.close()
                throw error
            }
        }
    }

    private val sizes = ConcurrentHashMap<Int, Size>()
    private var bandPage = -1
    private var bandDecoder: BitmapRegionDecoder? = null
    @Volatile private var closed = false

    override val count = if (zip == null) 1 else pages.size

    fun pageNames() = pages.map { it.name.substringAfterLast('/').take(160) }

    private fun stream(page: Int): InputStream {
        check(!closed) { "漫画已关闭" }
        return zip?.getInputStream(pages[page]) ?: file.inputStream()
    }

    // ZipFile does not check CRC on every runtime. Check all bytes once, before publication.
    fun validate() {
        val buffer = ByteArray(32 * 1024)
        for ((index, entry) in pages.withIndex()) {
            val crc = CRC32()
            var total = 0L
            stream(index).use { input ->
                while (true) {
                    checkInterrupted()
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    require(total <= entry.size) { "压缩包页面过大" }
                    crc.update(buffer, 0, n)
                }
            }
            require(total == entry.size && crc.value == entry.crc) { "压缩包页面损坏" }
            size(index)
        }
        decode(0, 64).recycle()
    }

    override fun size(page: Int): Size {
        check(!closed) { "漫画已关闭" }
        require(page in 0 until count) { "页码超出范围" }
        return sizes.computeIfAbsent(page) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            stream(page).use { input -> BitmapFactory.decodeStream(input, null, bounds) }
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法读取图片尺寸" }
            Size(bounds.outWidth, bounds.outHeight)
        }
    }

    override fun decode(page: Int, maxEdge: Int): Bitmap {
        require(maxEdge > 0)
        val original = size(page)
        val edge = maxEdge.coerceAtMost(MAX_EDGE)
        val longest = maxOf(original.width, original.height)
        var sample = Integer.highestOneBit((longest / edge).coerceAtLeast(1))
        val pixels = original.width.toLong() * original.height
        while (pixels / sample / sample > MAX_DECODE_PIXELS) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = stream(page).use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("无法解码图片")
        if (maxOf(decoded.width, decoded.height) <= edge) return decoded
        val target = fit(decoded.width, decoded.height, edge)
        return try {
            Bitmap.createScaledBitmap(decoded, target.width, target.height, true)
        } finally {
            decoded.recycle()
        }
    }

    @Synchronized
    override fun decodeBand(page: Int, top: Int, bottom: Int): Bitmap? {
        val original = size(page)
        require(top >= 0 && bottom > top && bottom <= original.height)
        if (bandPage != page) {
            bandDecoder?.recycle()
            bandDecoder = try {
                stream(page).use { BitmapRegionDecoder.newInstance(it) }
            } catch (_: IOException) {
                null
            }
            bandPage = page
        }
        val decoder = bandDecoder ?: return null
        val region = Rect(0, top, original.width, bottom)
        val pixels = original.width.toLong() * region.height()
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (pixels / inSampleSize / inSampleSize > MAX_DECODE_PIXELS / 4 ||
                maxOf(region.width(), region.height()) / inSampleSize > MAX_EDGE) {
                inSampleSize *= 2
            }
        }
        return decoder.decodeRegion(region, options)
    }

    @Synchronized
    override fun close() {
        closed = true
        bandDecoder?.recycle()
        bandDecoder = null
        zip?.close()
    }
}
