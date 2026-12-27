package dev.lethewind.omniread.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Kind
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.serialization.json.Json

/** Stored with each private copy. Reading the shelf never deserializes a whole paper. */
internal object BookIndex {
    private const val COVER_EDGE = 800
    private const val MAX_TEXT = 4_000_000
    private const val MAX_PAGE_TEXT = 24_000

    private fun directory(book: Book) = File(book.file.parentFile, "index")

    private class Metadata(val count: Int, val texts: List<String>, val cover: Bitmap)

    fun count(book: Book): Int = try {
        File(directory(book), "count").readText().toIntOrNull()?.takeIf { it > 0 } ?: 0
    } catch (_: IOException) {
        0
    }

    fun cover(book: Book, edge: Int): Bitmap? {
        if (book.sample || edge != COVER_EDGE) return null
        return BitmapFactory.decodeFile(File(directory(book), "cover.jpg").path)
    }

    fun pages(book: Book): List<String> {
        if (book.pageCount == 0) return emptyList()
        return try {
            Json.decodeFromString<List<String>>(File(directory(book), "pages.json").readText())
        } catch (_: IOException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    // Stage beside the target, including on upgrade from a library without indexes.
    fun build(book: Book): Book {
        val target = directory(book)
        val parent = requireNotNull(book.file.parentFile)
        val temp = Files.createTempDirectory(parent.toPath(), ".index-").toFile()
        try {
            val meta = when (book.kind) {
                Kind.COMIC -> ComicFile.open(book.file).use { comic ->
                    val titles = comic.pageNames().ifEmpty { listOf(book.title) }
                    Metadata(comic.count, titles, comic.decode(0, COVER_EDGE))
                }
                Kind.PDF -> withPdf(book.file) { pdf ->
                    Metadata(pdf.pageCount, pdfText(book.file, pdf), pdf.cover(COVER_EDGE))
                }
            }
            try {
                File(temp, "cover.jpg").outputStream().buffered().use {
                    if (!meta.cover.compress(Bitmap.CompressFormat.JPEG, 92, it)) throw IOException()
                }
            } finally {
                meta.cover.recycle()
            }
            File(temp, "pages.json").writeText(Json.encodeToString(meta.texts))
            File(temp, "count").writeText(meta.count.toString())
            checkInterrupted()
            if (!temp.renameTo(target) && count(book) == 0) throw IOException("无法保存图书索引")
            return book.copy(pageCount = meta.count)
        } finally {
            temp.deleteRecursively()
        }
    }

    private fun pdfText(file: File, pdf: PdfRenderer): List<String> {
        if (Build.VERSION.SDK_INT >= 35) {
            return extract(pdf.pageCount) { page ->
                pdf.openPage(page).use { it.textContents.map { run -> run.text } }
            }
        }
        if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) < 13) return emptyList()
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                PdfRendererPreV(descriptor).use { legacy ->
                    extract(legacy.pageCount) { page ->
                        legacy.openPage(page).use { it.textContents.map { run -> run.text } }
                    }
                }
            }
        } catch (_: Exception) {
            checkInterrupted()
            emptyList()
        }
    }

    private fun extract(count: Int, runs: (Int) -> List<String>): List<String> {
        val result = mutableListOf<String>()
        var remaining = MAX_TEXT
        for (page in 0 until minOf(count, 20_000)) {
            checkInterrupted()
            if (remaining == 0) break
            val text = try {
                val limit = minOf(remaining, MAX_PAGE_TEXT)
                buildString {
                    for (run in runs(page)) {
                        if (length >= limit) break
                        if (isNotEmpty()) appendLine()
                        append(run.take(limit - length))
                    }
                }.trim()
            } catch (_: Exception) {
                // Missing text on a page does not prevent reading its raster.
                ""
            }
            result += text
            remaining -= text.length
        }
        return result
    }
}
