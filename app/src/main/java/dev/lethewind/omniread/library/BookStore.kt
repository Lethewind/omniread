package dev.lethewind.omniread.library

import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Damage
import dev.lethewind.omniread.Kind
import dev.lethewind.omniread.omnipack.OmniPack
import dev.lethewind.omniread.omnipack.PackRefused
import dev.lethewind.omniread.omnipack.PackStore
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
private val bookId = Regex("[0-9a-f]{64}")

private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(32 * 1024)
        while (true) {
            checkInterrupted()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

// Multiple desks may open the same library. Only publication and listing share this lock.
private val publicationLock = Any()

internal class BookStore(private val root: File, private val omniPack: () -> Boolean = { true }) {
    fun books(openAsset: (String) -> InputStream): List<Book> {
        for (sample in samples) {
            val stored = synchronized(publicationLock) { readBook(File(root, sample.id)) }
            if (stored != null && stored.damage == null) continue
            val asset = try {
                openAsset(sample.path)
            } catch (_: FileNotFoundException) {
                continue
            }
            try {
                asset.use { input ->
                    importBooks {
                        add(sample.title, sample.id) { output -> input.copyChecked(output, MAX_BOOK_BYTES) }
                    }
                }
            } catch (_: IOException) {
                // A sample that cannot be written must not keep the reader from the other books.
                checkInterrupted()
            }
        }
        val books = synchronized(publicationLock) {
            for (id in retiredSamples) File(root, id).deleteRecursively()
            root.listFiles().orEmpty().filterNot { it.name.startsWith('.') }.mapNotNull(::readBook)
        }
        return books.map { book ->
            if (book.sample || book.pageCount > 0 || book.damage != null) book
            else try {
                BookIndex.build(book)
            } catch (_: Exception) {
                checkInterrupted()
                book.copy(damage = inspect(book))
            }
        }.sortedWith(
            compareByDescending<Book> { it.sample }.thenBy(naturalOrder) { it.title }.thenBy { it.id }
        )
    }

    /** A broken copy is still listed, so that its notes stay reachable and nothing vanishes unannounced. */
    private fun readBook(dir: File): Book? {
        val sample = samples.firstOrNull { it.id == dir.name }
        if (!dir.isDirectory || sample == null && !bookId.matches(dir.name)) return null
        val title = sample?.title ?: try {
            File(dir, "title.txt").readText().trim()
        } catch (_: IOException) {
            ""
        }.ifEmpty { "未命名图书" }
        val stored = Format.entries.firstOrNull { File(dir, it.filename).isFile }
        val pack = PackStore.current(dir) != null
        val format = stored ?: if (pack || !indexedAsComic(dir)) Format.PDF else Format.ARCHIVE
        val file = File(dir, format.filename)
        val book = Book(dir.name, title, format.kind, file, sample != null, pack = pack,
            damage = if (stored == null) Damage.MISSING else glance(file, format))
        return if (book.sample) book else book.copy(pageCount = BookIndex.count(book))
    }

    private fun indexedAsComic(dir: File): Boolean {
        val names = BookIndex.pages(Book(dir.name, "", Kind.COMIC, File(dir, Format.ARCHIVE.filename), pageCount = 1))
        return names.isNotEmpty() && names.all { it.isImageName() }
    }

    /** Cheap enough for every listing. [inspect] is the thorough check. */
    private fun glance(file: File, format: Format): Damage? {
        val intact = try {
            when (format) {
                Format.PDF -> file.header() == "%PDF-"
                Format.ARCHIVE -> file.header().startsWith("PK")
                Format.IMAGE -> file.length() > 0
            }
        } catch (_: IOException) {
            false
        }
        return if (intact) null else Damage.CORRUPT
    }

    /** The id of an imported book is the hash of its content, so the verdict does not depend on a renderer. */
    fun inspect(book: Book): Damage? {
        val stored = synchronized(publicationLock) { readBook(File(root, book.id)) } ?: return Damage.MISSING
        if (stored.damage != null || stored.sample) return stored.damage
        return try {
            if (sha256(stored.file) == stored.id) null else Damage.CORRUPT
        } catch (_: IOException) {
            // Unreadable for now is no reason to suggest deleting anything.
            checkInterrupted()
            null
        }
    }

    fun remove(book: Book) {
        require(!book.sample && bookId.matches(book.id))
        val deleted = File(root, ".removed-${UUID.randomUUID()}")
        synchronized(publicationLock) {
            val dir = File(root, book.id)
            if (!dir.exists()) return
            require(book.file.parentFile == dir)
            if (!dir.renameTo(deleted)) throw IOException("图书正在使用")
        }
        deleted.deleteRecursively()
    }

    fun importBooks(notice: (String) -> Unit = {}, collect: Batch.() -> Unit): List<Book> {
        Files.createDirectories(root.toPath())
        val temp = Files.createTempDirectory(root.toPath(), ".import-").toFile()
        try {
            val batch = Batch(temp, omniPack).apply(collect)
            checkInterrupted()
            val books = synchronized(publicationLock) { publish(batch.pending.values) }
            batch.messages().forEach(notice)
            return books
        } finally {
            temp.deleteRecursively()
        }
    }

    // Move each complete directory within the same filesystem. Keep existing copies on rollback.
    // A stored copy that is broken gives way to the new one; its id, and so its notes, stay the same.
    private fun publish(pending: Collection<Book>): List<Book> {
        val created = mutableListOf<File>()
        val attach = mutableListOf<Pair<File, File>>()
        val replaced = mutableListOf<Pair<File, File>>()
        try {
            val published = pending.map { book ->
                checkInterrupted()
                val dest = File(root, book.id)
                val source = checkNotNull(book.file.parentFile)
                val stored = readBook(dest)
                if (stored != null && inspect(stored) == null) {
                    attach += source to dest
                    stored
                } else {
                    if (dest.exists()) {
                        val aside = File(root, ".replaced-${UUID.randomUUID()}")
                        if (!dest.renameTo(aside)) throw IOException("图书正在使用")
                        replaced += dest to aside
                    }
                    if (!source.renameTo(dest)) throw IOException("无法保存书籍")
                    created.add(dest)
                    book.copy(file = File(dest, book.file.name))
                }
            }
            for ((dest, aside) in replaced) if (PackStore.current(dest) == null) PackStore.adopt(aside, dest)
            // Last, so that a batch failing earlier leaves every stored book as it was.
            attach.forEach { (source, dest) -> PackStore.adopt(source, dest) }
            replaced.forEach { (_, aside) -> aside.deleteRecursively() }
            return published.map { it.copy(pack = PackStore.current(File(root, it.id)) != null) }
        } catch (error: Throwable) {
            created.forEach { it.deleteRecursively() }
            replaced.forEach { (dest, aside) -> aside.renameTo(dest) }
            throw error
        }
    }

    class Batch(private val temp: File, private val omniPack: () -> Boolean = { true }) {
        internal val pending = linkedMapOf<String, Book>()
        internal val notices = linkedSetOf<String>()
        private val skipped = mutableListOf<Pair<String, String>>()
        private var total = 0L

        /** Skipped files share one message, so that a folder full of packs does not queue up toasts. */
        internal fun messages(): List<String> = if (skipped.isEmpty()) notices.toList() else {
            val names = skipped.take(3).joinToString("") { "「${it.first}」" } + if (skipped.size > 3) "等" else ""
            notices.toList() + "已跳过 ${skipped.size} 个文件$names：${skipped.first().second}"
        }

        fun add(
            title: String,
            sampleId: String? = null,
            documentsOnly: Boolean = false,
            /** The name or the sender says this is an .omnipack, whatever its bytes look like. */
            pack: Boolean = false,
            expectedSha256: String? = null,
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
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256 != null && !expectedSha256.equals(hash, ignoreCase = true)) {
                throw PackRefused("sha256", "无法导入：文件内容与发送方声明的 SHA-256 不一致")
            }
            if (sampleId == null && (pack || OmniPack.looksLike(payload))) {
                try {
                    addPack(title, dir, payload)
                } catch (refused: PackRefused) {
                    dir.deleteRecursively()
                    throw refused
                }
                return
            }
            val id = sampleId ?: hash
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

        /** For a folder: a refused pack is reported by name and the other books still import. */
        fun addOrSkip(
            name: String, title: String, pack: Boolean, write: (OutputStream) -> Unit,
        ) {
            try {
                add(title, pack = pack, write = write)
            } catch (refused: PackRefused) {
                skipped += name to refused.message.orEmpty()
            }
        }

        /** Stores the verified PDF as an ordinary book; its identity is the hash of the PDF. */
        private fun addPack(title: String, dir: File, container: File) {
            if (!omniPack()) {
                throw PackRefused("disabled", "OmniPack 支持已在设置中关闭。请在设置中打开后重新导入。")
            }
            val pdf = File(dir, Format.PDF.filename)
            val pack = try {
                pdf.outputStream().buffered().use { OmniPack.read(container, it) }
            } catch (interrupted: InterruptedIOException) {
                throw interrupted
            } catch (rejected: OmniPack.Rejected) {
                throw PackStore.refusal(rejected.code)
            } catch (_: Exception) {
                throw PackStore.refusal("structure")
            }
            checkInterrupted()
            PackStore.stage(container, pack, dir)
            if (!container.delete()) throw IOException("无法整理暂存文件")
            val previous = pending[pack.docSha256]
            if (previous != null) {
                PackStore.adopt(dir, checkNotNull(previous.file.parentFile))
                dir.deleteRecursively()
            } else {
                val name = title.trim().take(256).ifBlank { "未命名" }
                File(dir, "title.txt").writeText(name)
                pending[pack.docSha256] = BookIndex.build(Book(pack.docSha256, name, Kind.PDF, pdf))
            }
            if (pack.problems.isNotEmpty()) notices += PackStore.notice(pack.problems)
        }
    }
}
