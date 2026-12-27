package dev.lethewind.omniread.library

import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Kind
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.file.Files
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

internal const val MAX_BOOK_BYTES = 512L * 1024 * 1024
internal const val MAX_IMAGE_BYTES = 64L * 1024 * 1024
private const val MAX_BATCH_BYTES = 2L * 1024 * 1024 * 1024

internal fun checkInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
}

internal fun InputStream.copyChecked(out: OutputStream, limit: Long, expected: Long = -1): Long {
    require(expected <= limit) { "文件过大" }
    var total = 0L
    val buffer = ByteArray(32 * 1024)
    while (true) {
        checkInterrupted()
        val count = read(buffer)
        if (count < 0) break
        total += count
        require(total <= limit) { "文件过大" }
        out.write(buffer, 0, count)
    }
    if (expected >= 0 && total != expected) throw IOException("文件长度不符")
    return total
}

internal enum class Format(val filename: String, val kind: Kind) {
    ARCHIVE("book.cbz", Kind.COMIC),
    IMAGE("page.img", Kind.COMIC),
    PDF("book.pdf", Kind.PDF),
}

private data class Sample(val id: String, val path: String, val title: String)
private val samples = listOf(
    // New artwork needs a new ID, or saved captions and bookmarks of the old pages would land on it.
    Sample("sample-comic-2", "samples/comic.cbz", "星降る図書館"),
    Sample("sample-paper", "samples/paper.pdf", "Offline Reading on Spatial Devices"),
)

private val retiredSamples = listOf("sample-comic")

// Multiple desks may open the same library. Only publication and listing share this lock.
private val publicationLock = Any()

internal class BookStore(private val root: File) {
    fun books(openAsset: (String) -> InputStream): List<Book> {
        for (sample in samples) {
            if (synchronized(publicationLock) { readBook(File(root, sample.id)) } != null) continue
            val asset = try {
                openAsset(sample.path)
            } catch (_: FileNotFoundException) {
                continue
            }
            asset.use { input ->
                importBooks {
                    add(sample.title, sample.id) { output -> input.copyChecked(output, MAX_BOOK_BYTES) }
                }
            }
        }
        val books = synchronized(publicationLock) {
            for (id in retiredSamples) File(root, id).deleteRecursively()
            root.listFiles().orEmpty().filterNot { it.name.startsWith('.') }.mapNotNull(::readBook)
        }
        return books.map { book ->
            if (book.sample || book.pageCount > 0) book
            else try {
                BookIndex.build(book)
            } catch (_: Exception) {
                checkInterrupted()
                book
            }
        }.sortedWith(
            compareByDescending<Book> { it.sample }.thenBy(naturalOrder) { it.title }.thenBy { it.id }
        )
    }

    private fun readBook(dir: File): Book? {
        val title = File(dir, "title.txt")
        if (!title.isFile) return null
        val format = Format.entries.firstOrNull { File(dir, it.filename).isFile } ?: return null
        val sample = samples.firstOrNull { it.id == dir.name }
        val book = Book(dir.name, sample?.title ?: title.readText(), format.kind,
            File(dir, format.filename), sample = sample != null)
        return if (book.sample) book else book.copy(pageCount = BookIndex.count(book))
    }

    fun remove(book: Book) {
        require(!book.sample && book.id.matches(Regex("[0-9a-f]{64}")))
        val deleted = File(root, ".removed-${UUID.randomUUID()}")
        synchronized(publicationLock) {
            val dir = File(root, book.id)
            val stored = readBook(dir) ?: return
            require(stored.file == book.file && !stored.sample)
            if (!dir.renameTo(deleted)) throw IOException("图书正在使用")
        }
        deleted.deleteRecursively()
    }

    fun importBooks(collect: Batch.() -> Unit): List<Book> {
        Files.createDirectories(root.toPath())
        val temp = Files.createTempDirectory(root.toPath(), ".import-").toFile()
        try {
            val batch = Batch(temp).apply(collect)
            checkInterrupted()
            return synchronized(publicationLock) { publish(batch.pending.values) }
        } finally {
            temp.deleteRecursively()
        }
    }

    // Move each complete directory within the same filesystem. Keep existing copies on rollback.
    private fun publish(pending: Collection<Book>): List<Book> {
        val created = mutableListOf<File>()
        try {
            return pending.map { book ->
                checkInterrupted()
                val dest = File(root, book.id)
                readBook(dest) ?: run {
                    val source = checkNotNull(book.file.parentFile)
                    if (!source.renameTo(dest)) throw IOException("无法保存书籍")
                    created.add(dest)
                    book.copy(file = File(dest, book.file.name))
                }
            }
        } catch (error: Throwable) {
            created.forEach { it.deleteRecursively() }
            throw error
        }
    }

    class Batch(private val temp: File) {
        internal val pending = linkedMapOf<String, Book>()
        private var total = 0L

        fun add(
            title: String,
            sampleId: String? = null,
            documentsOnly: Boolean = false,
            write: (OutputStream) -> Unit,
        ) {
            checkInterrupted()
            val dir = Files.createTempDirectory(temp.toPath(), "book-").toFile()
            val payload = File(dir, "content")
            val digest = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(payload.outputStream().buffered(), digest).use(write)
            val bytes = payload.length()
            total += bytes
            require(bytes in 1..MAX_BOOK_BYTES && total <= MAX_BATCH_BYTES) { "文件为空或过大" }
            val id = sampleId ?: digest.digest().joinToString("") { "%02x".format(it) }
            if (id in pending) {
                dir.deleteRecursively()
                return
            }
            val format = validateBook(payload)
            require(!documentsOnly || format != Format.IMAGE) { "请选择 PDF、CBZ 或 ZIP 文档" }
            val file = File(dir, format.filename)
            if (!payload.renameTo(file)) throw IOException("无法保存书籍")
            val name = title.trim().take(256).ifBlank { "未命名" }
            File(dir, "title.txt").writeText(name)
            val book = Book(id, name, format.kind, file, sample = sampleId != null)
            pending[id] = if (book.sample) book else BookIndex.build(book)
        }
    }
}
