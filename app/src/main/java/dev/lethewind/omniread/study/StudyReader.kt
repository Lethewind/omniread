package dev.lethewind.omniread.study

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.isVisible
import dev.lethewind.omniread.Note
import dev.lethewind.omniread.Ornament
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.R
import dev.lethewind.omniread.Reader
import dev.lethewind.omniread.ReadingStore
import dev.lethewind.omniread.library.copyChecked
import dev.lethewind.omniread.omnipack.ArchivedNote
import dev.lethewind.omniread.omnipack.NotesArchive
import dev.lethewind.omniread.omnipack.NotesHeader
import dev.lethewind.omniread.omnipack.NotesMerge
import dev.lethewind.omniread.omnipack.PackText
import dev.lethewind.omniread.omnipack.archiveId
import dev.lethewind.omniread.omnipack.contentId
import dev.lethewind.omniread.omnipack.NotesRefused
import dev.lethewind.omniread.ReaderSession
import dev.lethewind.omniread.command
import dev.lethewind.omniread.describe
import dev.lethewind.omniread.divide
import dev.lethewind.omniread.dp
import dev.lethewind.omniread.isTextInputFocused
import dev.lethewind.omniread.label
import dev.lethewind.omniread.panels.FloatingPanels
import dev.lethewind.omniread.row
import dev.lethewind.omniread.tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

class StudyReader(
    context: Context,
    private val session: ReaderSession,
    overlay: FrameLayout = FrameLayout(context),
) : Reader(context) {
    private val scope = CoroutineScope(session.scope.coroutineContext + SupervisorJob(session.scope.coroutineContext[Job]))
    private val document = StudyDocument(session.book, session.directory, context.assets,
        usePack = ReadingStore.shared(context).omniPack)
    private var count = 0
    private var requested = session.progress.page
    private lateinit var state: StudyNotes
    private lateinit var sidebar: StudySidebar
    private var saving = false
    private var exporting = false

    private val page = StudyPageView(context, scope, document, ::turn, ::updateTools, session::message)
    private val content = context.row()
    private val toolbar = Ornament(context)
    private var arranging = false
    private var tools = emptyList<Any>()
    private var percentage: TextView? = null
    init {
        isFocusable = true
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        clipChildren = false
        content.clipChildren = false
        val canvas = FrameLayout(context).apply {
            // The shadow of the sheet extends beyond the page view.
            clipChildren = false
            addView(page, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
                topMargin = context.dp(6)
                bottomMargin = context.dp(6)
            })
            addView(overlay)
        }
        content.addView(canvas, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply { bottomMargin = context.dp(BELOW) })
        addView(toolbar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        overlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reserve(overlay) }
        overlay.setOnHierarchyChangeListener(object : OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View, child: View) = Unit
            override fun onChildViewRemoved(parent: View, child: View) = reserve(overlay)
        })
        toolbar.visibility = GONE
        page.isFocusable = true
        page.isFocusableInTouchMode = true
        page.defaultFocusHighlightEnabled = false
        page.setOnClickListener {
            if (arranging) arrange(false) else {
                focusPage()
                session.toggleChrome()
                if (count > 0) showTools(toolbar.visibility != VISIBLE)
            }
        }
        scope.launch {
            try {
                val total = document.open()
                require(total > 0)
                ready(total)
                awaitCancellation()
            } catch (error: CancellationException) {
                throw error
            } catch (_: SecurityException) {
                showError("文档受密码保护或无法访问")
            } catch (_: Exception) {
                showError("无法打开此 PDF，请检查文件是否完整")
                session.unreadable()
            } finally {
                document.close()
            }
        }
    }

    /** Cards inside this window share the canvas with the page. Independent windows need no space. */
    private fun reserve(overlay: FrameLayout) {
        val panels = overlay.children.filterIsInstance<FloatingPanels>().firstOrNull()
        val left = panels?.leftRail ?: 0
        val right = panels?.rightRail ?: 0
        val current = page.layoutParams as FrameLayout.LayoutParams
        val fits = overlay.width - left - right >= context.dp(240)
        // A small window has room for either the sheet or the cards, never at the cost of the text.
        val crowded = !fits && ::sidebar.isInitialized && sidebar.visibility == VISIBLE
        overlay.visibility = if (crowded) INVISIBLE else VISIBLE
        val start = if (fits) left else 0
        val end = if (fits) right else 0
        if (current.leftMargin == start && current.rightMargin == end) return
        // Layout is already running when the rails report their size.
        page.post {
            page.layoutParams = current.apply {
                leftMargin = start
                rightMargin = end
            }
        }
    }

    private fun showError(reason: String) {
        content.removeAllViews()
        content.addView(context.label(reason, 18).apply { gravity = Gravity.CENTER },
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    private fun ready(total: Int) {
        count = total
        state = StudyNotes(session.progress, total)
        sidebar = StudySidebar(
            context, scope, session, document, state, total, { page.page }, ::jump, ::visit, ::record, ::exportNotes,
            ::exportArchive, { session.pickNotesArchive(::importArchive) },
        ) {
            updateTools()
            if (!sidebar.isVisible) focusPage()
        }
        content.addView(sidebar, LinearLayout.LayoutParams(sidebarWidth(width), LayoutParams.MATCH_PARENT).apply {
            setMargins(context.dp(4), context.dp(6), context.dp(20), context.dp(10))
        })
        showTools(true)
        updateTools()
        goTo(requested)
        if (state.pins != session.progress.pins) persist()
        showPanels()
        focusPage()
    }

    // Volume keys keep touch mode active, so the page must be focusable before the first key.
    private fun focusPage() {
        if (isShown && !isTextInputFocused) page.requestFocus()
    }

    private fun sidebarWidth(available: Int): Int {
        val preferred = context.dp(400)
        return if (available > 0) minOf(preferred, available - context.dp(20)) else preferred
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (::sidebar.isInitialized && w > 0) {
            sidebar.layoutParams = sidebar.layoutParams.apply { width = sidebarWidth(w) }
        }
    }

    private fun showTools(visible: Boolean) {
        toolbar.visibility = if (visible) VISIBLE else GONE
        content.layoutParams = (content.layoutParams as LayoutParams).apply {
            bottomMargin = if (visible) context.dp(BELOW) else 0
        }
    }

    private fun arrange(open: Boolean) {
        arranging = open
        updateTools()
        if (!open) focusPage()
    }

    private fun updateTools() {
        if (count == 0) return
        // Pinching reports every step, so only the number may change then.
        percentage?.text = "${page.percentage}%"
        val next = listOf(arranging, page.selecting, page.region != null, page.paper, sidebar.collapsed)
        if (tools == next) return
        tools = next
        percentage = null
        toolbar.buildTray(if (arranging) ({ viewTools() }) else null)
        toolbar.build { studyTools() }
    }

    private fun LinearLayout.studyTools() {
        tool(R.drawable.ic_contents, "目录") { sidebar.contents(page.page) }
        tool(R.drawable.ic_search, "检索") { sidebar.search() }
        tool(R.drawable.ic_marks, "书签") { sidebar.bookmarks() }
        if (document.brief != null) tool(R.drawable.ic_quote, "简报") { sidebar.briefing() }
        divide()
        tool(R.drawable.ic_back, "上页") { turn(-1) }
        tool(R.drawable.ic_forward, "下页") { turn(1) }
        divide()
        val framed = page.region != null
        val crop = when {
            page.selecting -> "取消框选"
            framed -> "清除选区"
            else -> "框选"
        }
        command(crop, R.drawable.ic_crop, active = page.selecting || framed) {
            sidebar.hide()
            page.toggleSelection()
        }
        val area = if (framed) "选区" else "全页"
        tool(R.drawable.ic_tear_left, "${area}撕左") { tear(true) }
        tool(R.drawable.ic_tear_right, "${area}撕右") { tear(false) }
        divide()
        tool(R.drawable.ic_appearance, "显示", active = arranging) { arrange(!arranging) }
        tool(R.drawable.ic_notes, "笔记") { (sidebar.source ?: currentSource())?.let(sidebar::notes) }
        command("伴读", R.drawable.ic_spark, primary = true) { (sidebar.source ?: currentSource())?.let(sidebar::companion) }
        if (sidebar.collapsed) tool(R.drawable.ic_sidebar, "展开侧栏", active = true) { sidebar.expand() }
    }

    private fun LinearLayout.viewTools() {
        tool(R.drawable.ic_minus, "缩小") { page.zoom(0.8f) }
        command("${page.percentage}%") { page.resetZoom() }.apply {
            describe("适合页面")
            minWidth = context.dp(64)
            percentage = this
        }
        tool(R.drawable.ic_plus, "放大") { page.zoom(1.25f) }
        divide()
        for (paper in Paper.entries) command(paper.label, active = paper == page.paper) { page.use(paper) }.apply {
            // The hairline keeps the darkest sheet visible on the glass.
            setCompoundDrawablesRelative(GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(paper.swatch)
                setStroke(context.dp(1), 0x40FFFFFF)
                setBounds(0, 0, context.dp(14), context.dp(14))
            }, null, null, null)
            compoundDrawablePadding = context.dp(8)
        }
    }

    private fun currentSource(): SourcePage? {
        if (page.selecting) {
            session.message("请先在页面内拖动框选")
            return null
        }
        return SourcePage(page.page, page.region ?: wholePage)
    }

    override fun goTo(page: Int) {
        requested = page
        if (count > 0 && scope.isActive) jump(SourcePage(page.coerceIn(0, count - 1)))
    }

    private fun jump(source: SourcePage) = jump(source, null)

    private fun jump(source: SourcePage, query: String?) {
        if (!scope.isActive || source.page !in 0 until count) return
        sidebar.collapse()
        show(source, query)
    }

    private fun visit(source: SourcePage, query: String) {
        if (width < context.dp(960)) return jump(source, query)
        if (scope.isActive && source.page in 0 until count) show(source, query)
    }

    /** Marks the words of [query], or else the region the jump was about. A plain page turn marks nothing. */
    private fun show(source: SourcePage, query: String?) {
        page.show(source)
        if (query != null) page.spotlight { document.locate(source.page, query) }
        else if (source.region != wholePage) page.spotlight { listOf(source.region) }
        session.report(source.page, count)
    }

    override fun bookmarksChanged() {
        if (count > 0) sidebar.bookmarksChanged()
    }

    private fun turn(delta: Int) {
        val next = page.page + delta
        if (next in 0 until count) goTo(next)
    }

    private fun persist() = session.updateStudy(state.pins, state.notes)

    private fun showPanels() {
        session.panels.show(session.directory, state.pins,
            jump = { jump(SourcePage(it)) },
            dismiss = {
                if (scope.isActive && state.dismiss(it)) {
                    persist()
                    showPanels()
                }
            },
            select = { if (scope.isActive) sidebar.companion(SourcePage(it)) },
        )
    }

    private fun save(block: suspend () -> Unit) {
        if (saving) {
            session.message("正在保存，请稍候")
            return
        }
        saving = true
        scope.launch {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                session.message("保存失败，请检查页面和存储空间")
            } finally {
                saving = false
            }
        }
    }

    private fun tear(leftSide: Boolean) {
        val source = currentSource() ?: return
        if (state.full) {
            session.message("最多保留 ${StudyNotes.MAX_PINS} 张，请先收纳一张")
            return
        }
        save {
            val pin = document.save(source, leftSide)
            if (state.attach(pin)) {
                persist()
                showPanels()
            }
        }
    }

    private fun record(source: SourcePage, text: String?, saved: () -> Unit) = save {
        val pin = state.sourceFor(source) ?: document.save(source, false)
        val body = text ?: document.text(source).text.ifBlank { IMAGE_EXCERPT }
        state.record(pin, body)
        persist()
        session.message(when {
            text != null -> "已保存笔记"
            body == IMAGE_EXCERPT -> "未提取到文字，已保存为图像摘录"
            else -> "已保存摘录"
        })
        saved()
    }

    private suspend fun compose(notes: List<Note>, pictures: Boolean): String {
        val sha = paperSha256()
        return withContext(Dispatchers.IO) {
            val entries = notes.map { note ->
                val region = note.pin?.region ?: wholePage
                val order = document.layout?.pages?.getOrNull(note.page)?.let { PackText.order(it, region) }
                noteEntry(note, document.text(SourcePage(note.page, region)).text, order ?: 0)
            }
            markdown(session.book.title, entries, document.outline, sha, if (pictures) document::imageBytes else null)
        }
    }

    private fun copyNotes(notes: List<Note>, text: String) {
        try {
            val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
            clipboard.setPrimaryClip(ClipData.newPlainText("研读笔记", text))
            session.message("已复制 ${notes.size} 条笔记")
        } catch (_: RuntimeException) {
            // The clipboard travels through a size-limited system transaction.
            session.message("笔记过长，无法复制，请改用导出")
        }
    }

    private fun exportNotes(notes: List<Note>, mode: NoteExport) {
        if (exporting) return
        exporting = true
        scope.launch {
            try {
                val result = compose(notes, pictures = mode == NoteExport.FULL)
                val name = session.book.title.replace(Regex("""[\\/:*?"<>|]"""), "_").take(100)
                when (mode) {
                    NoteExport.CLIPBOARD -> copyNotes(notes, result)
                    NoteExport.LIGHT -> session.export("$name-研读笔记-纯文字.md", result)
                    NoteExport.FULL -> session.export("$name-研读笔记.md", result)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                session.message("生成笔记失败，请检查摘录图片")
            } finally {
                exporting = false
            }
        }
    }

    private fun exportArchive() {
        if (exporting) return
        val notes = state.notes
        if (notes.isEmpty()) return session.message("还没有可导出的批注")
        exporting = true
        scope.launch {
            try {
                val name = session.book.title.replace(Regex("""[\\/:*?"<>|]"""), "_").take(100)
                val archive = File(context.cacheDir, "notes-export" + NotesArchive.SUFFIX)
                writeArchive(notes, archive)
                session.exportNotesArchive(name + NotesArchive.SUFFIX, archive)
            } catch (error: CancellationException) {
                throw error
            } catch (refused: NotesRefused) {
                session.message(refused.message.orEmpty())
            } catch (_: Exception) {
                session.message("生成批注包失败，请检查剩余空间")
            } finally {
                exporting = false
            }
        }
    }

    private suspend fun paperSha256(): String = withContext(Dispatchers.IO) {
        // Imported books are named by their hash; the bundled sample is not.
        session.book.id.takeIf { !session.book.sample } ?: NotesArchive.sha256(session.book.file.readBytes())
    }

    private suspend fun writeArchive(notes: List<Note>, archive: File) {
        val seen = HashSet<String>()
        val items = notes.map { note ->
            val region = note.pin?.region ?: wholePage
            val stem = note.contentId
            val id = (sequenceOf(note.archiveId, stem) + generateSequence(2) { it + 1 }.map { "$stem-$it" }).first(seen::add)
            val block = document.layout?.pages?.getOrNull(note.page)?.blocks?.map { block ->
                val width = minOf(block.box.x1, region.right) - maxOf(block.box.x0, region.left)
                val height = minOf(block.box.y1, region.bottom) - maxOf(block.box.y0, region.top)
                block to maxOf(0f, width) * maxOf(0f, height)
            }?.filter { it.second > 0 }?.maxByOrNull { it.second }?.first
            val crop = note.pin?.image?.takeIf { it.isNotBlank() && File(it).name == it }
                ?.let { File(session.directory, it) }
            ArchivedNote(
                id, note.page, block?.id ?: "page", block?.column ?: 0,
                region, document.text(SourcePage(note.page, region)).text.take(4_000), note.text, crop,
            )
        }
        val sha = paperSha256()
        val brief = document.brief
        // The upstream decoder also refuses a topic that ends in punctuation.
        val topic = brief?.topic?.trimEnd('.', '_')?.ifEmpty { null } ?: "paper-${sha.take(12)}"
        val header = NotesHeader(sha, session.book.title, brief?.space ?: "omniread", topic)
        withContext(Dispatchers.IO) { NotesArchive.write(archive, header, items) }
    }

    private fun importArchive(uri: Uri) {
        if (exporting) return
        exporting = true
        scope.launch {
            try {
                session.message(readArchive(uri).message)
            } catch (error: CancellationException) {
                throw error
            } catch (refused: NotesRefused) {
                session.message(refused.message.orEmpty())
            } catch (_: Exception) {
                session.message("无法导入批注，请检查文件和读取权限")
            } finally {
                exporting = false
            }
        }
    }

    private suspend fun pinFor(note: ArchivedNote): Pin? = when {
        note.crop != null -> withContext(Dispatchers.IO) {
            val id = UUID.randomUUID().toString()
            val image = "study-$id.png"
            session.directory.mkdirs()
            note.crop.copyTo(File(session.directory, image))
            Pin(id, note.page, note.region, image, false)
        }
        note.region != wholePage -> document.save(SourcePage(note.page, note.region), false)
        else -> null
    }

    private suspend fun readArchive(uri: Uri): NotesMerge {
        val staging = withContext(Dispatchers.IO) {
            Files.createTempDirectory(context.cacheDir.toPath(), "notes-").toFile()
        }
        try {
            val sha = paperSha256()
            val bundle = withContext(Dispatchers.IO) {
                val copy = File(staging, "archive.zip")
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException()
                input.use { from -> copy.outputStream().use { from.copyChecked(it, NotesArchive.MAX_BYTES) } }
                NotesArchive.read(copy, sha, count, staging)
            }
            val plan = NotesMerge.plan(state.notes, bundle.notes, bundle.exportedAt)
            val ready = plan.changes.map { change ->
                val picture = change.picture
                change.index to if (picture == null) change.note else change.note.copy(pin = pinFor(picture))
            }
            if (ready.isNotEmpty()) {
                state.merge(
                    ready.mapNotNull { (index, note) -> index?.let { it to note } }.toMap(),
                    ready.filter { it.first == null }.map { it.second },
                )
                persist()
                sidebar.notesChanged()
            }
            return plan
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { staging.deleteRecursively() }
        }
    }

    // ViewRootImpl can consume the first navigation key before Activity.dispatchKeyEvent
    // when leaving touch mode restores default focus. Give the page focus before that search.
    private val touchModeListener = ViewTreeObserver.OnTouchModeChangeListener { inTouchMode ->
        if (!inTouchMode && count > 0 && !sidebar.isVisible && isShown && hasWindowFocus() && !rootView.hasFocus()) {
            page.requestFocus()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnTouchModeChangeListener(touchModeListener)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && count > 0 && !sidebar.isVisible && !rootView.hasFocus()) focusPage()
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnTouchModeChangeListener(touchModeListener)
        super.onDetachedFromWindow()
    }

    override fun handleKey(event: KeyEvent): Boolean {
        if (count == 0 || isTextInputFocused) return false
        val code = event.keyCode
        val vertical = code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_DPAD_UP
        // Only the D-pad navigates a focused pane or the contents list.
        if (vertical && sidebar.isVisible && (sidebar.source == null || sidebar.hasFocus())) return false
        val step = when (code) {
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_DPAD_DOWN -> 1
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_DPAD_UP -> -1
            else -> 0
        }
        if (step != 0) {
            // Claim repeats and key-up even at the page limits, before system volume handling.
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) turn(step)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP -> turn(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN -> turn(1)
            KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> page.zoom(1.25f)
            KeyEvent.KEYCODE_MINUS -> page.zoom(0.8f)
            else -> return false
        }
        return true
    }

    override fun onBack(): Boolean {
        when {
            ::sidebar.isInitialized && sidebar.visibility == VISIBLE -> sidebar.hide()
            arranging -> arrange(false)
            page.selecting || page.region != null -> page.toggleSelection()
            page.percentage != 100 -> page.resetZoom()
            else -> return false
        }
        return true
    }

    override fun close() {
        scope.cancel()
    }

    private companion object {
        const val BELOW = 54
    }
}
