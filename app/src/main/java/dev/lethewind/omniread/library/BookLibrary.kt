package dev.lethewind.omniread.library

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import dev.lethewind.omniread.Book
import dev.lethewind.omniread.ComicPages
import dev.lethewind.omniread.Damage
import dev.lethewind.omniread.Entry
import dev.lethewind.omniread.Kind
import dev.lethewind.omniread.Library
import dev.lethewind.omniread.ReadingStore
import dev.lethewind.omniread.Source
import dev.lethewind.omniread.studyDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File

class BookLibrary(context: Context) : Library {
    private val app = context.applicationContext
    private val settings get() = ReadingStore.shared(app)
    private val store by lazy { BookStore(File(app.filesDir, "library")) { settings.omniPack } }

    override suspend fun books(): List<Book> = runInterruptible(Dispatchers.IO) {
        store.books { app.assets.open(it) }
    }

    override suspend fun importFile(
        uri: Uri, documentsOnly: Boolean, expectedSha256: String?, notice: (String) -> Unit,
    ): Book {
        settings.load()
        return runInterruptible(Dispatchers.IO) {
            app.contentResolver.importFile(uri, store, documentsOnly, expectedSha256, notice)
        }
    }

    override suspend fun importTree(uri: Uri, notice: (String) -> Unit): List<Book> {
        settings.load()
        return runInterruptible(Dispatchers.IO) {
            DocumentTree(app.contentResolver, uri).importInto(store, notice)
        }
    }

    override suspend fun remove(book: Book) = runInterruptible(Dispatchers.IO) {
        store.remove(book)
        app.studyDirectory(book).deleteRecursively()
        Unit
    }

    override suspend fun inspect(book: Book): Damage? = runInterruptible(Dispatchers.IO) { store.inspect(book) }

    override suspend fun browse(source: Source, url: String, auth: String?): List<Entry> =
        runInterruptible(Dispatchers.IO) { RemoteBooks.browse(source, url, auth) }

    override suspend fun download(
        source: Source, entry: Entry, auth: String?, notice: (String) -> Unit,
    ): Book {
        settings.load()
        return runInterruptible(Dispatchers.IO) { RemoteBooks.download(source, entry, auth, store, notice) }
    }

    override suspend fun cover(book: Book, maxEdge: Int): Bitmap = withContext(Dispatchers.IO) {
        BookIndex.cover(book, maxEdge) ?: when (book.kind) {
            Kind.PDF -> pdfCover(book.file, maxEdge)
            Kind.COMIC -> ComicFile.open(book.file).use { it.decode(0, maxEdge) }
        }
    }

    override suspend fun openComic(book: Book): ComicPages {
        require(book.kind == Kind.COMIC) { "请选择漫画" }
        var opened: ComicPages? = null
        try {
            return runInterruptible(Dispatchers.IO) {
                ComicFile.open(book.file).also { opened = it }
            }
        } catch (error: Throwable) {
            // Cancellation can win the hand-off from IO to the reader's scope.
            opened?.close()
            throw error
        }
    }
}
