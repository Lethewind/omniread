package dev.lethewind.omniread.library

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import dev.lethewind.omniread.Book
import java.io.IOException
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val MAX_DOCUMENTS = 20_000
private const val MAX_DEPTH = 32

private data class Item(val id: String, val name: String, val mime: String, val bytes: Long) {
    val directory get() = mime == Document.MIME_TYPE_DIR
    val image get() = name.isImageName() || mime.isImageMime()
}

private fun Cursor.name(fallback: String): String {
    val column = getColumnIndex(OpenableColumns.DISPLAY_NAME)
    return if (column < 0) fallback else getString(column)?.takeIf { it.isNotBlank() } ?: fallback
}

private fun Cursor.bytes(): Long {
    val column = getColumnIndex(OpenableColumns.SIZE)
    return if (column < 0 || isNull(column)) -1 else getLong(column)
}

private fun ContentResolver.copy(uri: Uri, output: OutputStream, limit: Long, bytes: Long): Long {
    require(bytes <= limit) { "文件过大" }
    val input = openInputStream(uri) ?: throw IOException("无法打开文件")
    return input.use { it.copyChecked(output, limit, bytes) }
}

internal fun ContentResolver.importFile(
    uri: Uri,
    store: BookStore,
    documentsOnly: Boolean = false,
    expectedSha256: String? = null,
    notice: (String) -> Unit = {},
): Book {
    require(uri.scheme == "content" || uri.scheme == "file") { "文档地址无效" }
    val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "未命名"
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    val metadata = if (uri.scheme == "file") null else try {
        query(uri, columns, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.name(fallback) to cursor.bytes() else null
        }
    } catch (_: UnsupportedOperationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
    val (name, bytes) = metadata ?: (fallback to -1L)
    return store.importBooks(notice) {
        add(name.bookTitle(), documentsOnly = documentsOnly, pack = name.isPackName(),
            expectedSha256 = expectedSha256) { output -> copy(uri, output, MAX_BOOK_BYTES, bytes) }
    }.single()
}

internal class DocumentTree(private val resolver: ContentResolver, private val tree: Uri) {
    private val seen = mutableSetOf<String>()
    private var count = 0

    private fun document(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    fun importInto(store: BookStore, notice: (String) -> Unit = {}): List<Book> {
        val root = DocumentsContract.getTreeDocumentId(tree)
        val columns = arrayOf(Document.COLUMN_DISPLAY_NAME)
        val title = resolver.query(document(root), columns, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.name("图片集") else null
        }
        return store.importBooks(notice) { visit(root, title ?: "图片集", 0) }
    }

    private fun children(id: String): List<Item> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
        )
        val items = mutableListOf<Item>()
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw IOException("无法列出目录")
        cursor.use {
            val key = it.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            val type = it.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
            while (it.moveToNext()) {
                checkInterrupted()
                require(++count <= MAX_DOCUMENTS) { "目录条目过多" }
                val child = it.getString(key)
                val name = it.name(child.substringAfterLast('/'))
                if (name.isHiddenName()) continue
                val mime = it.getString(type).orEmpty().substringBefore(';').trim().lowercase()
                val item = Item(child, name, mime, it.bytes())
                if (item.directory || name.isBookName() || item.mime.isBookMime()) items.add(item)
            }
        }
        return items.sortedWith(compareBy<Item, String>(naturalOrder) { it.name }.thenBy { it.id })
    }

    private fun BookStore.Batch.visit(id: String, title: String, depth: Int) {
        if (!seen.add(id)) return
        require(depth <= MAX_DEPTH) { "目录嵌套过深" }
        val items = children(id)
        val images = items.filter { it.image }
        if (images.isNotEmpty()) add(title) { writeAlbum(images, it) }
        for (item in items) {
            if (item.directory) {
                visit(item.id, item.name, depth + 1)
            } else if (!item.image) {
                addOrSkip(item.name, item.name.bookTitle(), item.name.isPackName()) { output ->
                    resolver.copy(document(item.id), output, MAX_BOOK_BYTES, item.bytes)
                }
            }
        }
    }

    // Persist page order independently of provider enumeration and duplicate display names.
    private fun writeAlbum(images: List<Item>, output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            var remaining = MAX_BOOK_BYTES
            for ((index, image) in images.withIndex()) {
                val suffix = if (image.name.isImageName()) {
                    image.name.substringAfterLast('.')
                } else {
                    image.mime.substringAfter('/')
                }
                val name = index.toString().padStart(5, '0') + "." + suffix.lowercase()
                zip.putNextEntry(ZipEntry(name).apply { time = 0L })
                val limit = minOf(remaining, MAX_IMAGE_BYTES)
                remaining -= resolver.copy(document(image.id), zip, limit, image.bytes)
                zip.closeEntry()
            }
        }
    }
}
