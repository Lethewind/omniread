package dev.lethewind.omniread.study

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.annotation.RequiresApi
import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.library.BookIndex
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class StudyDocument(
    private val book: Book,
    private val directory: File,
    private val assets: AssetManager,
) {
    // Older renderers allow only one open page. Close waits for the same lock on IO.
    private val lock = Mutex()
    private var renderer: PdfRenderer? = null
    private var samples = emptyList<PageText>()
    private var indexed = emptyList<String>()
    private val articles = LruCache<Int, PageText>(80)

    suspend fun open(): Int = withContext(Dispatchers.IO) {
        lock.withLock {
            val descriptor = ParcelFileDescriptor.open(book.file, ParcelFileDescriptor.MODE_READ_ONLY)
            val pdf = try {
                PdfRenderer(descriptor)
            } catch (error: Exception) {
                descriptor.close()
                throw error
            }
            renderer = pdf
            if (!book.sample) indexed = BookIndex.pages(book)
            if (book.sample) {
                samples = try {
                    assets.open("samples/paper.json").bufferedReader().use { parseSample(it.readText()) }
                } catch (_: IOException) {
                    emptyList()
                }
            }
            pdf.pageCount
        }
    }

    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        lock.withLock {
            renderer?.close()
            renderer = null
            indexed = emptyList()
            articles.evictAll()
        }
    }

    private suspend fun <T> read(index: Int, block: (PdfRenderer.Page) -> T): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                checkNotNull(renderer).openPage(index).use(block)
            }
        }

    private val PdfRenderer.Page.size get() = PageSize(width, height)

    suspend fun size(index: Int) = read(index) { it.size }

    suspend fun tile(index: Int, tile: Raster) = read(index) { render(it, tile) }

    private fun render(page: PdfRenderer.Page, raster: Raster): Bitmap {
        val bitmap = Bitmap.createBitmap(raster.width, raster.height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        val matrix = Matrix().apply {
            setScale(raster.scale, raster.scale)
            postTranslate(-raster.x, -raster.y)
        }
        page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return bitmap
    }

    suspend fun image(source: SourcePage, maxEdge: Int): Bitmap = withContext(Dispatchers.IO) {
        val saved = source.pin?.let { file(it) }
        if (saved != null && saved.isFile) {
            val options = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
                BitmapFactory.decodeFile(saved.path, this)
                inJustDecodeBounds = false
                inSampleSize = 1
                val edge = maxOf(outWidth, outHeight)
                while (edge / inSampleSize > maxEdge * 2) inSampleSize *= 2
            }
            BitmapFactory.decodeFile(saved.path, options)?.let { return@withContext it }
        }
        read(source.page) { render(it, it.size.crop(source.region, maxEdge)) }
    }

    private fun file(pin: Pin): File? {
        val name = pin.image
        if (name.isBlank() || name == "." || name == ".." || File(name).name != name) return null
        return File(directory, name)
    }

    suspend fun save(source: SourcePage, left: Boolean): Pin = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val pin = Pin(id, source.page, source.region, "study-$id.png", left)
        val output = File(directory, pin.image)
        val bitmap = image(source.copy(pin = null), 2048)
        try {
            directory.mkdirs()
            output.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            pin
        } catch (error: Exception) {
            output.delete()
            throw error
        } finally {
            bitmap.recycle()
        }
    }

    suspend fun imageBytes(pin: Pin): ByteArray = withContext(Dispatchers.IO) {
        val saved = file(pin)
        if (saved != null && saved.isFile && saved.length() > 0) return@withContext saved.readBytes()
        // An older progress record may have outlived its original crop.
        val bitmap = image(SourcePage(pin.page, pin.region), 2048)
        try {
            val buffer = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer))
            buffer.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    val hasTextSource get() = samples.isNotEmpty() || indexed.isNotEmpty() || Build.VERSION.SDK_INT >= 35

    suspend fun text(source: SourcePage): PageText {
        val index = source.page
        val whole = source.region == wholePage
        val sample = samples.getOrNull(index)
        if (whole) {
            if (sample != null && sample.text.isNotBlank()) return sample
            articles.get(index)?.let { return it }
            indexed.getOrNull(index)?.let {
                return PageText(it.lineSequence().first().trim().take(48), it)
            }
        }
        val body = if (Build.VERSION.SDK_INT >= 35) {
            try {
                read(index) { extract(it, source.region) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ""
            }
        } else ""
        val title = sample?.title?.takeIf { whole && it.isNotBlank() }
            ?: body.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(48).orEmpty()
        return PageText(title, body).also { if (whole) articles.put(index, it) }
    }

    @RequiresApi(35)
    private fun extract(page: PdfRenderer.Page, region: Region): String {
        val content = page.textContents
        if (region == wholePage) return content.joinToString("\n") { it.text }.trim()
        val box = RectF(
            region.left * page.width, region.top * page.height,
            region.right * page.width, region.bottom * page.height,
        )
        // Some platform versions expose whole-page text without per-run bounds.
        val selected = if (content.any { it.bounds.isNotEmpty() }) {
            content
        } else {
            page.selectContent(
                SelectionBoundary(Point(box.left.toInt(), box.top.toInt())),
                SelectionBoundary(Point(box.right.toInt(), box.bottom.toInt())),
            )?.selectedTextContents.orEmpty()
        }
        // A single text run can span both columns. A crop may include only complete,
        // verifiably contained runs. Unbounded selections use the crop image alone.
        return selected.filter { run ->
            run.bounds.isNotEmpty() && run.bounds.all { !it.isEmpty && box.contains(it) }
        }.joinToString("\n") { it.text }.trim()
    }
}
