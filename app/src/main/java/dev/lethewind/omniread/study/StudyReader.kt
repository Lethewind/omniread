package dev.lethewind.omniread.study

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.EditText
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
import dev.lethewind.omniread.ReaderSession
import dev.lethewind.omniread.command
import dev.lethewind.omniread.describe
import dev.lethewind.omniread.divide
import dev.lethewind.omniread.dp
import dev.lethewind.omniread.label
import dev.lethewind.omniread.panels.FloatingPanels
import dev.lethewind.omniread.row
import dev.lethewind.omniread.tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class StudyReader(
    context: Context,
    private val session: ReaderSession,
    overlay: FrameLayout = FrameLayout(context),
) : Reader(context) {
    private val scope = CoroutineScope(session.scope.coroutineContext + SupervisorJob(session.scope.coroutineContext[Job]))
    private val document = StudyDocument(session.book, session.directory, context.assets)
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
        page.setOnClickListener {
            if (arranging) arrange(false) else {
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
        sidebar = StudySidebar(context, scope, session, document, state, total, ::jump, ::record, ::exportNotes)
        content.addView(sidebar, LinearLayout.LayoutParams(sidebarWidth(width), LayoutParams.MATCH_PARENT).apply {
            setMargins(context.dp(4), context.dp(6), context.dp(20), context.dp(10))
        })
        showTools(true)
        updateTools()
        goTo(requested)
        if (state.pins != session.progress.pins) persist()
        showPanels()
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
    }

    private fun updateTools() {
        if (count == 0) return
        // Pinching reports every step, so only the number may change then.
        percentage?.text = "${page.percentage}%"
        val next = listOf(arranging, page.selecting, page.region != null, page.paper)
        if (tools == next) return
        tools = next
        percentage = null
        toolbar.buildTray(if (arranging) ({ viewTools() }) else null)
        toolbar.build { studyTools() }
    }

    private fun LinearLayout.studyTools() {
        tool(R.drawable.ic_contents, "目录") { sidebar.contents(page.page) }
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

    private fun jump(source: SourcePage) {
        if (!scope.isActive || source.page !in 0 until count) return
        sidebar.hide()
        page.show(source)
        session.report(source.page, count)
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
        val body = text ?: document.text(source).text.ifBlank { "图像摘录" }
        state.record(pin, body)
        persist()
        session.message(if (text == null) "已保存摘录" else "已保存笔记")
        saved()
    }

    private fun exportNotes(notes: List<Note>) {
        if (exporting) return
        val title = session.book.title
        exporting = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { markdown(title, notes, document::imageBytes) }
                val name = title.replace(Regex("""[\\/:*?"<>|]"""), "_").take(100)
                session.export("$name-研读笔记.md", result)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                session.message("生成笔记失败，请检查摘录图片")
            } finally {
                exporting = false
            }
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

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnTouchModeChangeListener(touchModeListener)
        super.onDetachedFromWindow()
    }

    override fun handleKey(event: KeyEvent): Boolean {
        if (count == 0 || findFocus() is EditText) return false
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN || event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            // Let the contents list and other focused side panes keep vertical navigation.
            if (sidebar.isVisible && (sidebar.source == null || sidebar.hasFocus())) return false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                turn(if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1)
            }
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        when (event.keyCode) {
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
