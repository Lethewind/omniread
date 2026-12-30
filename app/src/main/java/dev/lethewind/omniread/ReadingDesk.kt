package dev.lethewind.omniread

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.net.Uri
import android.transition.Fade
import android.transition.TransitionManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.Window
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.lifecycle.findViewTreeLifecycleOwner
import dev.lethewind.omniread.omnipack.PackRefused
import dev.lethewind.omniread.comic.ComicReader
import dev.lethewind.omniread.comic.ComicView
import dev.lethewind.omniread.library.BookLibrary
import dev.lethewind.omniread.panels.PinPanels
import dev.lethewind.omniread.study.StudyReader
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun Context.studyDirectory(book: Book) =
    File(filesDir, "study/${UUID.nameUUIDFromBytes(book.id.encodeToByteArray())}")

// Resolve the live desk in this window, including when it is nested inside AndroidView.
internal fun Activity.dispatchPageKey(event: KeyEvent): Boolean =
    findViewById<ReadingDesk>(R.id.reading_desk)?.interceptPageKey(event) == true

internal val View.isTextInputFocused: Boolean
    get() {
        val focus = rootView.findFocus()
        return focus is EditText || focus?.onCheckIsTextEditor() == true
    }

private fun View.hostWindow(): Window? {
    val decor = rootView
    // An AndroidView in a separate container can share the launch activity's context.
    val ownerWindow = when (val owner = decor.findViewTreeLifecycleOwner()) {
        is Dialog -> owner.window
        is Activity -> owner.window
        else -> null
    }
    if (ownerWindow?.peekDecorView() === decor) return ownerWindow
    val activityWindow = context.hostActivity()?.window
    if (activityWindow?.peekDecorView() === decor) return activityWindow

    // A plain DecorView may expose no lifecycle owner. This framework field is optional.
    return runCatching {
        val field = decor.javaClass.getDeclaredField("mWindow")
        field.isAccessible = true
        field.get(decor) as? Window
    }.getOrNull()?.takeIf { it.peekDecorView() === decor }
}

private class PageKeyCallback(
    private val window: Window,
    private val original: Window.Callback,
    private var desk: ReadingDesk?,
) : Window.Callback by original {
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        desk?.interceptPageKey(event) == true || original.dispatchKeyEvent(event)

    // Kotlin delegation skips the two Java default methods on Window.Callback.
    override fun onPointerCaptureChanged(hasCapture: Boolean) = original.onPointerCaptureChanged(hasCapture)

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) =
        original.onProvideKeyboardShortcuts(data, menu, deviceId)

    fun detach() {
        // A later wrapper may retain this callback or already own the window.
        desk = null
        if (window.callback === this) window.callback = original
    }
}

class ReadingDesk(context: Context) : FrameLayout(context) {
    private val library: Library = BookLibrary(context.applicationContext)
    private val store = ReadingStore.shared(context)
    private val bridge = VisionBridge()
    private val loading = context.label("", 17, Ink.text, true).apply {
        gravity = Gravity.CENTER
        isClickable = true
        setBackgroundColor(0xD90C0D10.toInt())
    }
    private lateinit var scope: CoroutineScope
    private lateinit var dialogs: DeskDialogs
    private lateinit var shelf: Shelf
    private var documents: Documents? = null
    private var session: Session? = null
    private var operation: Job? = null
    private var books = emptyList<Book>()
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (drawer.isOpen) drawer.close()
            else if (session?.reader?.onBack() != true) closeReader()
        }
    }

    private val drawer = Drawer(context, ::focusDrawer)
    private var pageKeyCallback: PageKeyCallback? = null
    private val unhandledKey = ViewCompat.OnUnhandledKeyEventListenerCompat { _, event -> interceptPageKey(event) }

    init {
        id = R.id.reading_desk
        setBackgroundColor(Ink.backdrop)
        setOnApplyWindowInsetsListener { _, insets ->
            val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            setPadding(edges.left, edges.top, edges.right, edges.bottom)
            insets
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // PhoneWindow can route volume to media immediately if the host callback declines it.
        val window = hostWindow()
        val original = window?.callback
        if (original != null) {
            pageKeyCallback = PageKeyCallback(window, original, this)
            window.callback = pageKeyCallback
        }
        ViewCompat.addOnUnhandledKeyEventListener(this, unhandledKey)
        scope = MainScope()
        dialogs = DeskDialogs(context, scope, store, bridge, library, drawer, ::refresh, ::addAndOpen, ::removeBook)
        shelf = Shelf(context, library, scope, dialogs, ::pick, ::openBook) { sort ->
            store.update { it.copy(shelfSort = sort) }
            refresh()
        }
        addView(shelf)
        addView(drawer)
        addView(loading)
        context.hostActivity()?.let { activity ->
            activity.onBackPressedDispatcher.addCallback(back)
            documents = Documents(activity, scope, ::message, dialogs::rescueNotes, ::importBook)
        }
        scope.launch { store.writeErrors.collect { message("阅读记录保存失败，请检查可用存储空间") } }
        load()
    }

    private fun load() {
        loading.text = "正在打开书架…"
        loading.visibility = VISIBLE
        loading.setOnClickListener(null)
        scope.launch {
            try {
                val saved = store.load()
                if (store.recovered) message("阅读记录已损坏，已在本机保留原文件并重建记录")
                try {
                    val key = withContext(Dispatchers.IO) { ServiceKeys().read(saved.endpoint) }
                    bridge.configure(saved.endpoint, key)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    bridge.configure(Endpoint())
                    message("已启用离线伴读，请在设置中重新填写 API Key")
                }
                books = library.books()
                refresh()
                loading.visibility = GONE
                context.hostActivity()?.let { acceptBooks(it.bookIntents) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                loading.text = "无法打开书架，点按重试"
                loading.setOnClickListener { load() }
            }
        }
    }

    // The content below a sheet must not take directional focus from it.
    private fun focusDrawer(open: Boolean) {
        for (index in 0 until childCount) {
            val view = getChildAt(index) as? ViewGroup ?: continue
            if (view !== drawer) view.descendantFocusability = if (open) FOCUS_BLOCK_DESCENDANTS else FOCUS_BEFORE_DESCENDANTS
        }
        back.isEnabled = open || session != null
        if (!open) {
            drawer.clearFocus()
            focusReader()
        }
    }

    private fun focusReader() {
        if (!isTextInputFocused) session?.reader?.requestFocus()
    }

    private fun refresh() = shelf.display(books, store.state)

    private fun pick() {
        val chooser = documents ?: return message("文件选择器不可用")
        dialogs.importBook({ chooser.pick(false) }, { chooser.pick(true) })
    }

    private fun runOperation(label: String, error: String, action: suspend () -> Unit) {
        if (operation?.isActive == true) return
        loading.text = label
        loading.visibility = VISIBLE
        operation = scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (refused: PackRefused) {
                explain(refused.message.orEmpty())
            } catch (_: Exception) {
                message(error)
            } finally {
                loading.visibility = GONE
            }
        }
    }

    private fun acceptBooks(inbox: BookIntents) {
        scope.launch {
            for (intent in inbox.requests) {
                operation?.join()
                runOperation("正在打开文档…", "无法打开，请检查文档格式或重新授权读取") {
                    importAndOpen(tree = false) { listOf(library.importIntent(context, intent, it)) }
                }
            }
        }
    }

    private fun importBook(uri: Uri, tree: Boolean) {
        runOperation("正在导入…", "无法导入，请检查文件格式和读取权限") {
            importAndOpen(tree) {
                if (tree) library.importTree(uri, it) else listOf(library.importFile(uri, notice = it))
            }
        }
    }

    private suspend fun importAndOpen(tree: Boolean, add: suspend ((String) -> Unit) -> List<Book>) {
        store.load()
        val notices = mutableListOf<String>()
        val added = add(notices::add)
        books = (added + library.books()).distinctBy { it.id }
        refresh()
        when (added.size) {
            0 -> message("没有可导入的文档或图片")
            1 -> {
                drawer.close()
                closeReader()
                showReader(added.single())
            }
            else -> message("已导入 ${added.size} 本图书")
        }
        notices.forEach(::explain)
    }

    private fun removeBook(book: Book) {
        runOperation("正在删除…", "删除失败，请重试") {
            library.remove(book)
            store.update { it.copy(progress = it.progress - book.id) }
            books = books.filterNot { it.id == book.id }
            refresh()
        }
    }

    private fun addAndOpen(book: Book) {
        books = (listOf(book) + books).distinctBy { it.id }
        refresh()
        openBook(book)
    }

    private fun openBook(book: Book, page: Int? = null) {
        if (session != null) return
        if (book.damage != null) return explainDamage(book)
        runOperation("正在打开…", "文件读取失败，请检查文档或重新导入") {
            try {
                showReader(book)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                val damage = library.inspect(book) ?: throw failure
                markDamaged(book, damage)
                return@runOperation
            }
            if (page != null) session?.reader?.goTo(page)
        }
    }

    private fun markDamaged(book: Book, damage: Damage) {
        val broken = book.copy(damage = damage)
        books = books.map { if (it.id == book.id) broken else it }
        refresh()
        explainDamage(broken)
    }

    private fun explainDamage(book: Book) = dialogs.damaged(book) {
        documents?.pick(false) ?: message("文件选择器不可用")
    }

    private suspend fun showReader(book: Book) {
        val directory = withContext(Dispatchers.IO) {
            context.studyDirectory(book).apply { check(isDirectory || mkdirs()) }
        }
        val pages = if (book.kind == Kind.COMIC) library.openComic(book) else null
        val next = Session(book, directory)
        session = next
        try {
            next.reader = if (pages == null) StudyReader(context, next, next.overlay) else ComicReader(context, next, pages)
            next.start()
        } catch (failure: Exception) {
            if (next.reader == null && pages != null) scope.launch(Dispatchers.IO) { pages.close() }
            closeReader()
            throw failure
        }
    }

    private fun closeReader() {
        val current = session ?: return
        session = null
        back.isEnabled = false
        current.dispose()
        shelf.visibility = VISIBLE
        refresh()
    }

    internal fun interceptPageKey(event: KeyEvent): Boolean = when (event.keyCode) {
        KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP -> handleReaderKey(event)
        else -> false
    }

    private fun handleReaderKey(event: KeyEvent): Boolean {
        val reader = session?.reader ?: return false
        if (drawer.isOpen || loading.isShown || !reader.isShown || windowVisibility != VISIBLE) return false
        if (isTextInputFocused) return false
        return reader.handleKey(event)
    }

    // A focused reader can claim hardware keys even before the IME and window policy.
    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean =
        interceptPageKey(event) || super.dispatchKeyEventPreIme(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        handleReaderKey(event) || super.dispatchKeyEvent(event)

    override fun onDetachedFromWindow() {
        ViewCompat.removeOnUnhandledKeyEventListener(this, unhandledKey)
        pageKeyCallback?.detach()
        pageKeyCallback = null
        dialogs.close()
        back.remove()
        documents?.close()
        documents = null
        closeReader()
        scope.cancel()
        removeAllViews()
        super.onDetachedFromWindow()
    }

    private fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    private fun explain(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    private inner class Session(override val book: Book, override val directory: File) : ReaderSession {
        override val scope = CoroutineScope(this@ReadingDesk.scope.coroutineContext + SupervisorJob(this@ReadingDesk.scope.coroutineContext[Job]))
        override val progress get() = store.state.reading(book.id)
        override val ai: Inference get() = bridge.active
        val overlay = FrameLayout(context)
        override val panels: Panels = PinPanels(overlay)
        override val spatialCore get() = store.state.spatialCore
        override fun setSpatialCore(on: Boolean) = store.update { it.copy(spatialCore = on) }
        private val content = context.column().apply {
            clipChildren = false
            background = if (book.kind == Kind.COMIC) Room.cinema() else Room.study()
        }
        var reader: Reader? = null
        private val bar = ReadingBar(
            context, book, ::closeReader, { toggleBookmark(progress.page) },
            { dialogs.bookmarks(progress) { reader?.goTo(it) } }, dialogs::settings
        )

        fun start() {
            store.changeBook(book.id) { it }
            bar.update(progress)
            content.addView(bar)
            content.addView(requireNotNull(reader), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            shelf.visibility = GONE
            addView(content, indexOfChild(drawer))
            back.isEnabled = true
            focusReader()
        }

        override fun toggleBookmark(page: Int) {
            if (session !== this) return
            store.changeBook(book.id) { it.withBookmark(page) }
            bar.update(progress)
            reader?.bookmarksChanged()
        }

        override fun report(page: Int, total: Int, comic: ComicView?) {
            if (session !== this || page !in 0 until total) return
            val changed = progress.page != page || progress.total != total
            if (!changed && progress.comic == comic) return
            store.changeBook(book.id) { it.copy(page = page, total = total, comic = comic) }
            if (changed) bar.update(progress)
        }

        override fun updateStudy(pins: List<Pin>, notes: List<Note>) {
            if (session !== this) return
            store.changeBook(book.id) { it.copy(pins = pins.toList(), notes = notes.toList()) }
        }

        override fun updateCaptions(captions: List<Caption>) {
            if (session !== this) return
            store.changeBook(book.id) { it.copy(captions = captions.toList()) }
        }

        override fun toggleChrome() {
            if (content.isLaidOut) {
                TransitionManager.beginDelayedTransition(content, Fade().addTarget(bar).setDuration(180))
            }
            bar.visibility = if (bar.visibility == VISIBLE) GONE else VISIBLE
        }

        override fun message(text: String) = this@ReadingDesk.message(text)

        override fun unreadable() {
            this@ReadingDesk.scope.launch {
                val damage = library.inspect(book) ?: return@launch
                if (session !== this@Session) return@launch
                closeReader()
                markDamaged(book, damage)
            }
        }

        override fun export(name: String, markdown: String) {
            documents?.export(name, markdown) ?: message("文件选择器不可用")
        }

        override fun exportNotesArchive(name: String, archive: File) {
            documents?.exportNotes(name, archive) ?: message("文件选择器不可用")
        }

        override fun pickNotesArchive(picked: (Uri) -> Unit) {
            documents?.pickNotes { if (session === this) picked(it) } ?: message("文件选择器不可用")
        }

        fun dispose() {
            reader?.close()
            panels.close()
            scope.cancel()
            removeView(content)
        }
    }
}
