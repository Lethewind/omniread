package dev.lethewind.omniread

import android.net.Uri
import android.content.Context
import android.graphics.Bitmap
import android.view.KeyEvent
import android.widget.FrameLayout
import dev.lethewind.omniread.comic.ComicView
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.Serializable

/** Normalized coordinates relative to the original page, before scaling or theming. */
@Serializable
data class Region(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(left >= 0 && top >= 0 && right <= 1 && bottom <= 1 && left < right && top < bottom)
    }
}

@Serializable
data class Pin(val id: String, val page: Int, val region: Region, val image: String, val leftSide: Boolean)

/** The archive id an imported note came with, and when that archive was written. */
@Serializable
data class NoteOrigin(val id: String, val at: Long = 0)

@Serializable
data class Note(val page: Int, val text: String, val pin: Pin? = null, val origin: NoteOrigin? = null)

@Serializable
data class Caption(
    val page: Int,
    val region: Region,
    val original: String,
    val translation: String,
    // Legacy captions have no provenance. Preserve them like user edits.
    val manual: Boolean = true,
)

@Serializable
data class Progress(
    val page: Int = 0,
    val total: Int = 0,
    val updated: Long = 0,
    val bookmarks: Set<Int> = emptySet(),
    val pins: List<Pin> = emptyList(),
    val notes: List<Note> = emptyList(),
    val captions: List<Caption> = emptyList(),
    val comic: ComicView? = null,
)

fun Progress.withBookmark(page: Int): Progress =
    copy(bookmarks = if (page in bookmarks) bookmarks - page else bookmarks + page)

enum class Engine { OFFLINE, OPENAI, HOMEWIN }

interface Inference {
    val engine: Engine
    val revision: Long get() = 0
    val visionScope: String? get() = null
    val textCompanion: Boolean get() = false
    /** Returns null on unavailability. The caller supplies its domain-specific offline result. */
    suspend fun ask(prompt: String, image: Bitmap? = null): String?
}

/** Each platform owns the lifetime of the floating views, the reader owns their data. */
interface Panels : Closeable {
    fun show(directory: File, pins: List<Pin>, jump: (Pin) -> Unit, dismiss: (Pin) -> Unit, select: (Pin) -> Unit)
}

/** All mutations on main. The host persists snapshots asynchronously across reader changes. */
interface ReaderSession {
    val book: Book
    val progress: Progress
    val directory: File
    val scope: CoroutineScope
    val ai: Inference
    val panels: Panels
    /** Optional native balloon repair for comics, off unless the reader turns it on. */
    val spatialCore: Boolean get() = false
    fun setSpatialCore(on: Boolean) {}
    fun report(page: Int, total: Int, comic: ComicView? = null)
    fun updateStudy(pins: List<Pin>, notes: List<Note>)
    /** Every change is followed by [Reader.bookmarksChanged]. */
    fun toggleBookmark(page: Int)
    fun updateCaptions(captions: List<Caption>)
    fun toggleChrome()
    fun message(text: String)
    /** The document failed to open. The host finds out whether the stored copy is broken. */
    fun unreadable() {}
    /** Write a Markdown file to a location selected by the user. */
    fun export(name: String, markdown: String)
    fun exportNotesArchive(name: String, archive: File) = message("当前无法导出批注包")
    fun pickNotesArchive(picked: (Uri) -> Unit) = message("当前无法导入批注包")
}

abstract class Reader(context: Context) : FrameLayout(context), Closeable {
    abstract fun goTo(page: Int)
    open fun handleKey(event: KeyEvent): Boolean = false
    open fun bookmarksChanged() = Unit
    open fun onBack(): Boolean = false
    override fun close() = Unit
}
