package dev.lethewind.omniread

import android.graphics.Bitmap
import android.net.Uri
import android.util.Size
import java.io.Closeable
import java.io.File
import kotlinx.serialization.Serializable

enum class Kind { COMIC, PDF }

/** What is wrong with a stored copy. Its reading record and notes are kept until the reader removes it. */
enum class Damage(val title: String) { MISSING("文件缺失"), CORRUPT("文件已损坏") }

/** A complete private copy, including any bundled sample. All page indices start at zero. */
data class Book(
    val id: String,
    val title: String,
    val kind: Kind,
    val file: File,
    val sample: Boolean = false,
    val pageCount: Int = 0,
    /** Has a layout or brief from an .omnipack. */
    val pack: Boolean = false,
    val damage: Damage? = null,
)

enum class Protocol { HTTP, WEBDAV, OPDS }

@Serializable
data class Source(val name: String, val url: String, val protocol: Protocol)

data class Entry(val title: String, val url: String, val directory: Boolean)

/** The reader owns this source. Decode and metadata reads run on the IO dispatcher. */
interface ComicPages : Closeable {
    val count: Int
    fun size(page: Int): Size
    fun decode(page: Int, maxEdge: Int): Bitmap
    /** Full-width source rows [top, bottom). Unsupported codecs can fall back to whole-page decoding. */
    fun decodeBand(page: Int, top: Int, bottom: Int): Bitmap? = null
}

/** All suspend operations dispatch blocking work off main. */
interface Library {
    suspend fun books(): List<Book>
    /** [notice] reports what was imported only in part. A refused pack throws with its reason. */
    suspend fun importFile(
        uri: Uri, documentsOnly: Boolean = false, expectedSha256: String? = null, notice: (String) -> Unit = {},
    ): Book
    suspend fun importTree(uri: Uri, notice: (String) -> Unit = {}): List<Book>
    suspend fun remove(book: Book)
    /** Reads the whole copy. Null if it is intact or could not be judged. */
    suspend fun inspect(book: Book): Damage? = null
    suspend fun browse(source: Source, url: String = source.url, auth: String? = null): List<Entry>
    suspend fun download(source: Source, entry: Entry, auth: String? = null, notice: (String) -> Unit = {}): Book
    suspend fun cover(book: Book, maxEdge: Int): Bitmap
    suspend fun openComic(book: Book): ComicPages
}
