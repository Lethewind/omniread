package dev.lethewind.omniread.study

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.content.PdfPageTextContent
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.annotation.RequiresApi
import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.library.BookIndex
import dev.lethewind.omniread.omnipack.Citation
import dev.lethewind.omniread.omnipack.Heading
import dev.lethewind.omniread.omnipack.PackStore
import dev.lethewind.omniread.omnipack.PackText
import dev.lethewind.omniread.omnipack.Sidecars
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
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
    private val rules: SelectionRules = SelectionRules(),
    /** Off: a book that came in a pack reads as the plain PDF it contains. */
    private val usePack: Boolean = true,
) {
    private var pack = Sidecars()
    val layout get() = pack.layout
    val brief get() = pack.brief
    val outline: List<Heading> by lazy { layout?.let(PackText::outline).orEmpty() }
    fun cite(ref: dev.lethewind.omniread.omnipack.OmniPack.Ref): Citation = PackText.citation(layout, ref)

    // Older renderers allow only one open page. Close waits for the same lock on IO.
    private val lock = Mutex()
    private var renderer: PdfRenderer? = null
    private var samples = emptyList<PageText>()
    private var indexed = emptyList<String>()
    private val articles = LruCache<Int, PageText>(80)

    val bitmaps = PageBitmaps()
    private val sizes = ConcurrentHashMap<Int, PageSize>()
    @Volatile var pageCount = 0
        private set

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
            if (!book.sample && usePack) {
                pack = PackStore.load(checkNotNull(book.file.parentFile), book.id)
            }
            if (book.sample) {
                samples = try {
                    assets.open("samples/paper.json").bufferedReader().use { parseSample(it.readText()) }
                } catch (_: IOException) {
                    emptyList()
                }
            }
            pdf.pageCount.also { pageCount = it }
        }
    }

    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        lock.withLock {
            renderer?.close()
            renderer = null
            indexed = emptyList()
            articles.evictAll()
            bitmaps.clear()
        }
    }

    private suspend fun <T> read(index: Int, block: (PdfRenderer.Page) -> T): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                checkNotNull(renderer).openPage(index).use(block)
            }
        }

    private val PdfRenderer.Page.size get() = PageSize(width, height)

    /** The size of a page that has been opened before. */
    fun knownSize(index: Int): PageSize? = sizes[index]

    suspend fun size(index: Int): PageSize = sizes[index] ?: read(index) { page -> page.size.also { sizes[index] = it } }

    // A cancelled render still finishes. Storing it under the lock lets the next request use it.
    suspend fun preview(index: Int): Bitmap = bitmaps.preview(index) ?: read(index) { page ->
        bitmaps.preview(index) ?: render(page, page.size.crop(wholePage, PREVIEW_EDGE)).also {
            sizes[index] = page.size
            bitmaps.putPreview(index, it)
        }
    }

    suspend fun tile(index: Int, tile: Raster): Bitmap = bitmaps.tile(index, tile) ?: read(index) { page ->
        bitmaps.tile(index, tile) ?: render(page, tile).also { bitmaps.putTile(index, tile, it) }
    }

    /** Where [query] is printed on a page. Empty when neither the layout nor the platform can tell. */
    suspend fun locate(index: Int, query: String): List<Region> {
        layout?.pages?.getOrNull(index)?.let { page ->
            val found = withContext(Dispatchers.Default) {
                PackText.places(page).firstNotNullOfOrNull { matchedRegions(query, it).ifEmpty { null } }
            }
            if (found != null) return found
        }
        return if (Build.VERSION.SDK_INT >= 35) read(index) { search(it, query) } else emptyList()
    }

    @RequiresApi(35)
    private fun search(page: PdfRenderer.Page, query: String): List<Region> {
        val lines = page.textContents.flatMap(::lines).mapNotNull { line ->
            line.text?.let { text -> page.size.region(line.box)?.let { text to it } }
        }
        matchedRegions(query, lines).ifEmpty { null }?.let { return it }
        // Without a box per line, the platform search still knows where the words are.
        return page.searchText(query.trim().replace(Regex("\\s+"), " ")).flatMap { it.bounds }
            .mapNotNull { page.size.region(PageBox(it.left, it.top, it.right, it.bottom)) }.distinct().take(24)
    }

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

    val hasTextSource get() = layout != null || samples.isNotEmpty() || indexed.isNotEmpty() || Build.VERSION.SDK_INT >= 35

    suspend fun text(source: SourcePage): PageText {
        val index = source.page
        val whole = source.region == wholePage
        layout?.pages?.getOrNull(index)?.let { page ->
            PackText.read(page, source.region)?.let { body ->
                val title = PackText.title(page).takeIf { whole } ?: body.lineSequence().first().trim().take(48)
                return PageText(title, body)
            }
        }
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
        if (content.all { it.text.isBlank() }) return ""
        // Some platform versions expose the page as one run without bounds. Selecting
        // all of its characters yields the same text with one box per printed line.
        val runs = if (content.any { it.bounds.isNotEmpty() }) {
            content
        } else {
            page.selectContent(SelectionBoundary(0), SelectionBoundary(content.sumOf { it.text.length }))
                ?.selectedTextContents.orEmpty()
        }
        val layout = TextLayout(page.size, runs.flatMap(::lines), rules)
        return layout.select(region).map { row ->
            row.mapNotNull { it.text ?: textAt(page, it.box) }.joinToString(" ")
        }.filter { it.isNotBlank() }.joinToString("\n")
    }

    @RequiresApi(35)
    private fun lines(run: PdfPageTextContent): List<TextLine> {
        val boxes = run.bounds.filterNot { it.isEmpty }.map { PageBox(it.left, it.top, it.right, it.bottom) }
        val texts = if (boxes.size == 1) listOf(run.text.trim())
            else run.text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return boxes.mapIndexed { index, box -> TextLine(box, if (texts.size == boxes.size) texts[index] else null) }
    }

    /** Reads one line by itself when a run does not say which of its words belong to which box. */
    @RequiresApi(35)
    private fun textAt(page: PdfRenderer.Page, box: PageBox): String? {
        val middle = ((box.top + box.bottom) / 2).roundToInt()
        val found = page.selectContent(
            SelectionBoundary(Point(box.left.roundToInt(), middle)),
            SelectionBoundary(Point(box.right.roundToInt(), middle)),
        )?.selectedTextContents.orEmpty()
        // The platform snaps to the nearest words, so accept only what really lies on this line.
        val line = RectF(box.left - 2, box.top, box.right + 2, box.bottom)
        return found.filter { run ->
            run.bounds.isNotEmpty() && run.bounds.all { line.contains(it.centerX(), it.centerY()) && it.width() <= line.width() }
        }.joinToString(" ") { it.text.trim() }.ifBlank { null }
    }

    private companion object {
        const val PREVIEW_EDGE = 1120
    }
}
