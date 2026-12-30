package dev.lethewind.omniread.study

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.children
import androidx.core.widget.doAfterTextChanged
import dev.lethewind.omniread.omnipack.Heading
import dev.lethewind.omniread.omnipack.OmniPack
import dev.lethewind.omniread.Engine
import dev.lethewind.omniread.Glass
import dev.lethewind.omniread.Ink
import dev.lethewind.omniread.Note
import dev.lethewind.omniread.PILL
import dev.lethewind.omniread.R
import dev.lethewind.omniread.ReaderSession
import dev.lethewind.omniread.action
import dev.lethewind.omniread.append
import dev.lethewind.omniread.column
import dev.lethewind.omniread.describe
import dev.lethewind.omniread.dp
import dev.lethewind.omniread.editor
import dev.lethewind.omniread.glass
import dev.lethewind.omniread.glyph
import dev.lethewind.omniread.icon
import dev.lethewind.omniread.iconAction
import dev.lethewind.omniread.label
import dev.lethewind.omniread.rounded
import dev.lethewind.omniread.row
import dev.lethewind.omniread.select
import dev.lethewind.omniread.surface
import dev.lethewind.omniread.unwrapped
import dev.lethewind.omniread.whiteCapsule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class StudySidebar(
    context: Context,
    private val scope: CoroutineScope,
    private val session: ReaderSession,
    private val document: StudyDocument,
    private val state: StudyNotes,
    private val pageCount: Int,
    private val currentPage: () -> Int,
    private val jump: (SourcePage) -> Unit,
    /** Follows a search hit. The list may stay beside the page while there is room for both. */
    private val visit: (SourcePage, String) -> Unit,
    private val record: (SourcePage, String?, () -> Unit) -> Unit,
    private val export: (List<Note>, NoteExport) -> Unit,
    private val exportArchive: () -> Unit,
    private val importArchive: () -> Unit,
    private val changed: () -> Unit,
) : LinearLayout(context) {
    private val gap = context.dp(12)
    private var pane: CoroutineScope? = null
    private var tab: Tab? = null
    private var target: SourcePage? = null
    private var stowed = emptyList<View>()
    private var found: SearchResult? = null
    // A pin and the same selection on the page share a draft for this reading session.
    private val drafts = mutableMapOf<SourcePage, String>()

    /** What an open companion or notes pane refers to. A collapsed one must not capture a new selection. */
    val source get() = target.takeIf { visibility == VISIBLE }
    val collapsed get() = stowed.isNotEmpty()

    init {
        orientation = VERTICAL
        val inset = context.dp(22)
        setPadding(inset, context.dp(16), inset, inset)
        background = context.glass(30, 0xF21A1B1E.toInt(), 22)
        visibility = GONE
    }

    fun hide() {
        if (pane == null) return
        clear()
        changed()
    }

    private fun clear() {
        pane?.cancel()
        pane = null
        tab = null
        target = null
        stowed = emptyList()
        dismissKeyboard()
        removeAllViews()
        visibility = GONE
    }

    private fun dismissKeyboard() {
        if (hasFocus()) context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
    }

    /** Gives the whole width back to the page. Drafts, answers and scroll positions stay as they are. */
    fun collapse() {
        if (pane == null || collapsed) return
        dismissKeyboard()
        stowed = children.toList()
        removeAllViews()
        visibility = GONE
        changed()
    }

    fun expand() {
        if (!collapsed) return
        // Bookmarks may have changed from the reading bar in the meantime.
        if (tab == Tab.BOOKMARKS) return bookmarks()
        val views = stowed
        stowed = emptyList()
        views.forEach(::addView)
        visibility = VISIBLE
        changed()
    }

    private enum class Tab(val title: String, val icon: Int = 0) {
        CONTENTS("目录"), SEARCH("检索"), BOOKMARKS("书签"), BRIEF("简报"),
        COMPANION("伴读", R.drawable.ic_spark), NOTES("笔记", R.drawable.ic_notes),
    }

    private fun show(tab: Tab, target: SourcePage?) {
        when (tab) {
            Tab.CONTENTS -> contents(currentPage())
            Tab.SEARCH -> search()
            Tab.BOOKMARKS -> bookmarks()
            Tab.BRIEF -> briefing()
            Tab.COMPANION -> target?.let(::companion)
            Tab.NOTES -> target?.let(::notes)
        }
    }

    private fun open(tab: Tab, target: SourcePage? = null): CoroutineScope {
        clear()
        this.tab = tab
        this.target = target
        val active = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext[Job]))
        pane = active
        visibility = VISIBLE
        addView(context.row().apply {
            addView(context.row().apply {
                val inset = context.dp(3)
                setPadding(inset, inset, inset, inset)
                background = context.rounded(Glass.well, PILL)
                // Finding a place and working on a source are separate groups.
                val shown = Tab.entries.filter { it != Tab.BRIEF || document.brief != null }
                for (entry in shown.filter { (it.icon == 0) == (tab.icon == 0) }) {
                    addView(context.action(entry.title) { if (entry != tab) show(entry, target) }.apply {
                        minHeight = context.dp(40)
                        select(entry == tab)
                        if (entry.icon != 0) glyph(entry.icon, if (entry == tab) Ink.accent else Ink.muted, 17)
                    })
                }
            })
            addView(View(context), LayoutParams(0, 1, 1f))
            addView(context.iconAction(R.drawable.ic_sidebar, "收起侧栏", 40, ::collapse))
            addView(context.iconAction(R.drawable.ic_close, "关闭", 40, ::hide))
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        changed()
        return active
    }

    private fun weighted() = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)

    private fun input(hintText: String) = context.editor(hintText).apply { maxLines = 4 }

    private fun LinearLayout.item(view: View, space: Int = gap) {
        addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = space })
    }

    private fun sourceHeader(active: CoroutineScope, source: SourcePage): View =
        context.row().apply {
            background = context.surface(0, 16)
            setPadding(0, context.dp(8), context.dp(8), context.dp(8))
            isFocusable = true
            val image = thumbnail()
            addView(image, context.dp(52), context.dp(66))
            addView(context.column().apply {
                addView(context.label(session.book.title, 15, bold = true).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(context.dp(3).toFloat(), 1f)
                })
                item(context.label(source.caption, 13, Ink.muted), context.dp(8))
            }, weighted().apply { marginStart = context.dp(14) })
            append(context.label("定位原页", 13, Ink.muted, true).apply { glyph(R.drawable.ic_jump, Ink.muted, 16) })
            setOnClickListener { jump(source) }
            active.launch { image.load(source) }
        }

    fun contents(current: Int) = contents(current, document.outline.isNotEmpty())

    private fun contents(current: Int, outline: Boolean) {
        val active = open(Tab.CONTENTS)
        val page = input("页码（1–$pageCount）").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_GO
        }
        fun go() {
            val number = page.text.toString().toIntOrNull()
            if (number == null || number !in 1..pageCount) session.message("请输入 1 到 $pageCount 之间的页码")
            else jump(SourcePage(number - 1))
        }
        page.setOnEditorActionListener { _, _, _ ->
            go()
            true
        }
        item(context.row().apply {
            addView(page, weighted())
            append(context.action("跳转", true, tap = ::go))
        })
        if (document.outline.isNotEmpty()) {
            item(context.action(if (outline) "按页浏览" else "查看大纲") { contents(current, !outline) })
        }
        if (outline) {
            addView(headings(document.outline), listParams())
        } else {
            addView(entries(active, List(pageCount, ::SourcePage), current = current).apply { setSelection(current) }, listParams())
        }
    }

    private fun scrolling(fill: LinearLayout.() -> Unit) = ScrollView(context).apply {
        addView(context.column().apply(fill))
    }

    /** A left-aligned entry of up to two lines. The page number leads, so cutting the text keeps it. */
    private fun reference() = context.label("", 14).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setLineSpacing(context.dp(4).toFloat(), 1f)
        minHeight = context.dp(44)
        setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
    }

    /** A pack may carry thousands of headings, so only the visible rows exist. */
    private fun headings(outline: List<Heading>) = ListView(context).apply {
        divider = null
        dividerHeight = context.dp(6)
        isVerticalScrollBarEnabled = false
        selector = context.rounded(Glass.hover, 16)
        isFastScrollEnabled = outline.size > 20
        adapter = object : BaseAdapter() {
            override fun getCount() = outline.size
            override fun getItem(position: Int) = outline[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val heading = outline[position]
                val row = convertView as? TextView ?: reference().apply { background = context.rounded(Glass.control, 16) }
                row.text = "第 ${heading.page + 1} 页 · ${heading.text}"
                row.setPaddingRelative(context.dp(if (heading.title) 14 else 34), row.paddingTop, row.paddingEnd,
                    row.paddingBottom)
                return row
            }
        }
        setOnItemClickListener { _, _, position, _ ->
            jump(SourcePage(outline[position].page, outline[position].region))
        }
    }

    fun briefing() {
        val brief = document.brief ?: return
        open(Tab.BRIEF)
        addView(scrolling {
            fun line(text: String, size: Int = 14, color: Int = Ink.text, space: Int = gap) {
                if (text.isNotBlank()) item(context.label(text, size, color).apply {
                    setLineSpacing(context.dp(4).toFloat(), 1f)
                }, space)
            }
            fun references(refs: List<OmniPack.Ref>) {
                for (ref in refs) {
                    val cited = document.cite(ref)
                    val region = cited.region
                    if (region == null || ref.page !in 0 until pageCount) {
                        line("第 ${ref.page + 1} 页 · 原文位置不可用", 13, Ink.muted, context.dp(6))
                    } else {
                        item(reference().apply {
                            text = "第 ${ref.page + 1} 页 · ${cited.excerpt}"
                            glyph(R.drawable.ic_jump)
                            isFocusable = true
                            background = context.surface(Glass.control, 16)
                            setOnClickListener { jump(SourcePage(ref.page, region)) }
                        }, context.dp(6))
                    }
                }
            }
            line("知识简报", 18)
            line("${brief.space} · ${brief.topic}", 13, Ink.muted, context.dp(6))
            references(brief.refs)
            for (analogy in brief.analogies) {
                line(analogy.title, 15, space = context.dp(20))
                line(analogy.summary)
                line(if (analogy.mismatchRisk.isBlank()) "" else "类比局限：${analogy.mismatchRisk}", 13, Ink.muted)
                line("来自 ${analogy.originSpace}", 12, Ink.muted, context.dp(4))
                references(analogy.refs)
            }
            if (brief.notes.isNotEmpty()) line("相关笔记", 15, space = context.dp(20))
            for (note in brief.notes) line(note.excerpt, 13)
        }, listParams())
    }

    fun notesChanged() = refreshNotes()

    private fun hint(text: String) = context.label(text, 14, Ink.muted).apply {
        gravity = Gravity.CENTER
        setLineSpacing(context.dp(5).toFloat(), 1f)
    }

    fun search() {
        val active = open(Tab.SEARCH)
        val status = context.label("", 13, Ink.muted).apply { setLineSpacing(context.dp(3).toFloat(), 1f) }
        val results = ListView(context).apply {
            divider = null
            dividerHeight = context.dp(4)
            isVerticalScrollBarEnabled = false
            selector = context.rounded(Glass.fill, 16)
        }
        fun display(result: SearchResult) {
            status.text = result.summary
            results.adapter = object : BaseAdapter() {
                override fun getCount() = result.hits.size
                override fun getItem(position: Int) = result.hits[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup) =
                    (convertView as? HitRow ?: HitRow()).apply { bind(result.hits[position]) }
            }
            results.setOnItemClickListener { _, _, position, _ -> visit(SourcePage(result.hits[position].page), result.query) }
        }
        val keyword = context.editor("输入关键词", single = true).apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(found?.query.orEmpty())
        }
        var running: Job? = null
        fun run() {
            val query = keyword.text.toString().trim()
            if (query.isEmpty()) {
                keyword.requestFocus()
                session.message("请输入要查找的关键词")
                return
            }
            running?.cancel()
            dismissKeyboard()
            status.text = "正在检索…"
            results.adapter = null
            running = active.launch {
                try {
                    val result = withContext(Dispatchers.Default) {
                        searchPages(query, pageCount) { document.text(SourcePage(it)) }
                    }
                    found = result
                    display(result)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    status.text = "检索失败，请重试"
                }
            }
        }
        keyword.setOnEditorActionListener { _, _, _ ->
            run()
            true
        }
        item(context.row().apply {
            addView(keyword, weighted())
            append(context.action("查找", true, tap = ::run))
        })
        item(status)
        addView(results, listParams())
        val previous = found
        if (previous == null) status.text = "在整份文档中查找，不区分大小写。" else display(previous)
    }

    fun bookmarks() {
        val active = open(Tab.BOOKMARKS)
        val page = currentPage()
        val pages = session.progress.bookmarks.filter { it in 0 until pageCount }.sorted()
        val marked = page in pages
        item(context.action(
            if (marked) "取消收藏第 ${page + 1} 页" else "收藏第 ${page + 1} 页", !marked,
            if (marked) R.drawable.ic_bookmark_on else R.drawable.ic_bookmark,
        ) { session.toggleBookmark(page) })
        if (pages.isEmpty()) addView(hint("收藏的页面会列在这里，点选即可跳转。"), listParams())
        else addView(entries(active, pages.map(::SourcePage), current = pages.indexOf(page)) {
            session.toggleBookmark(it.page)
        }, listParams())
    }

    fun bookmarksChanged() {
        if (tab == Tab.BOOKMARKS && !collapsed) bookmarks()
    }

    private fun listParams() = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = gap }

    fun companion(source: SourcePage) {
        val active = open(Tab.COMPANION, source)
        item(sourceHeader(active, source))
        val talk = context.column()
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(context.dp(24))
            addView(talk)
        }
        addView(scroll, listParams())
        val place = if (source.region == wholePage) "这一页" else "这个选区"
        val welcome = context.label("可以概括$place，也可以就其中的公式、图表或结论提问。", 14, Ink.muted).apply {
            gravity = Gravity.CENTER
            setPadding(gap * 2, gap * 2, gap * 2, gap * 2)
            setLineSpacing(context.dp(5).toFloat(), 1f)
        }
        talk.addView(welcome, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val question = input("对${place}提问")
        val controls = context.row()
        fun ask(query: String) {
            if (query.isBlank()) {
                question.requestFocus()
                session.message("请先输入问题，或直接概括")
                return
            }
            for (index in 0 until controls.childCount) controls.getChildAt(index).isEnabled = false
            val ai = session.ai
            talk.removeView(welcome)
            talk.addView(context.label(query, 15).apply {
                background = context.rounded(Glass.active, 20)
                setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
                setLineSpacing(context.dp(4).toFloat(), 1f)
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.END
                marginStart = context.dp(48)
                topMargin = if (talk.childCount == 0) 0 else gap * 2
            })
            val answer = context.label("正在阅读…", 15).apply {
                setTextIsSelectable(true)
                setLineSpacing(context.dp(6).toFloat(), 1f)
            }
            val reply = context.column().apply {
                // Prose needs air, not another box.
                setPadding(context.dp(2), context.dp(8), context.dp(2), context.dp(4))
                addView(answer)
            }
            talk.item(reply)
            scroll.post { scroll.smoothScrollTo(0, reply.top) }
            active.launch {
                try {
                    val result = askCompanion(ai, document, session.book.title, source, query, state.notes, pageCount)
                    answer.text = styled(result.text.replaceFirst(source.label, source.caption))
                    question.text.clear()
                    val citations = context.row()
                    for (page in result.pages) {
                        citations.append(context.action(citation(page)) {
                            jump(if (page == source.page) source else SourcePage(page))
                        }.apply { contentDescription = "跳转至第 ${page + 1} 页" }, 6)
                    }
                    reply.item(HorizontalScrollView(context).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(citations)
                    })
                    val note = "$query\n\n${result.text}" +
                        if (result.pages.none { citation(it) in result.text }) "\n\n${citation(source.page)}" else ""
                    reply.item(context.row().apply {
                        addView(context.action("存为笔记", icon = R.drawable.ic_notes) {
                            record(source, note) { if (active.isActive) notes(source) }
                        })
                        append(context.action("存为 Markdown") {
                            export(listOf(Note(source.page, note, source.pin)), NoteExport.FULL)
                        })
                    })
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    answer.text = "页面读取失败，请重新定位后再试"
                } finally {
                    for (index in 0 until controls.childCount) controls.getChildAt(index).isEnabled = true
                }
            }
        }
        controls.gravity = Gravity.BOTTOM
        controls.addView(context.action("概括", icon = R.drawable.ic_quote) { ask("简要概括内容") }.apply {
            minHeight = context.dp(48)
        })
        controls.addView(question, weighted().apply {
            marginStart = context.dp(8)
            marginEnd = context.dp(8)
        })
        controls.addView(context.iconAction(R.drawable.ic_send, "提问", 48) { ask(question.text.toString().trim()) }.apply {
            setCompoundDrawablesRelative(context.icon(R.drawable.ic_send, Ink.onAccent), null, null, null)
            background = context.whiteCapsule()
        })
        item(controls)
        val remote = session.ai.engine != Engine.OFFLINE
        val disclosure = if (source.region == wholePage) "提问时发送当前页和相关段落" else "提问时只发送选区内容"
        item(context.label(if (remote) disclosure else "离线摘要，在设备上处理", 12, Ink.faint).apply {
            gravity = Gravity.CENTER
        })
    }

    /** The provenance line and section title recede so that the answer itself is easy to scan. */
    private fun styled(text: String) = SpannableString(text).apply {
        fun mark(start: Int, end: Int) {
            setSpan(ForegroundColorSpan(Ink.faint), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(AbsoluteSizeSpan(13, true), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (text.startsWith("本地摘要")) mark(0, text.indexOf('\n').takeIf { it > 0 } ?: text.length)
        val related = text.indexOf("\n\n相关摘录\n")
        if (related >= 0) mark(related + 2, related + 6)
        // Blank separator lines need less height than a line of prose.
        var gapAt = text.indexOf("\n\n")
        while (gapAt >= 0) {
            setSpan(AbsoluteSizeSpan(7, true), gapAt + 1, gapAt + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            gapAt = text.indexOf("\n\n", gapAt + 2)
        }
    }

    fun notes(source: SourcePage) {
        // A page turn may have stowed an unfinished note about the previous page.
        val resumeDraft = collapsed && target?.copy(pin = null) in drafts
        if (tab == Tab.NOTES && (target == source || resumeDraft)) return expand()
        showNotes(source)
    }

    private fun refreshNotes() {
        if (tab != Tab.NOTES) return
        val wasCollapsed = collapsed
        showNotes(checkNotNull(target))
        if (wasCollapsed) collapse()
    }

    private fun showNotes(source: SourcePage) {
        val active = open(Tab.NOTES, source)
        // Short windows cannot hold the whole pane. Everything above the exports scrolls, so that
        // the exports stay on screen; tall windows give the spare height to the list.
        val body = context.column()
        addView(ScrollView(context).apply {
            isFillViewport = true
            // Stays drawn, to show that there is more when the pane does scroll.
            isScrollbarFadingEnabled = false
            addView(body)
        }, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        body.item(sourceHeader(active, source))
        val key = source.copy(pin = null)
        val editor = input("记录想法…").apply {
            minLines = 2
            gravity = Gravity.TOP
            drafts[key]?.let {
                setText(it)
                setSelection(it.length)
            }
            doAfterTextChanged { body ->
                if (body.isNullOrEmpty()) drafts.remove(key) else drafts[key] = body.toString()
            }
        }
        body.item(editor)
        body.item(context.row().apply {
            addView(context.action("摘录", icon = R.drawable.ic_quote) {
                record(source, null, ::refreshNotes)
            }, weighted())
            addView(context.action("保存笔记", true, R.drawable.ic_check) {
                val draft = editor.text.toString()
                if (draft.isBlank()) session.message("请输入笔记内容")
                else record(source, draft.trim()) {
                    // Saving the image can finish after another edit or a change of pane.
                    if (drafts[key] == draft) drafts.remove(key)
                    refreshNotes()
                }
            }, weighted().apply { marginStart = context.dp(10) })
        })
        body.item(context.row().apply {
            addView(context.action("导出批注包", icon = R.drawable.ic_export) { exportArchive() }.apply {
                describe("导出 .omninotes.zip")
            }, weighted())
            addView(context.action("导入批注包") { importArchive() }.apply {
                describe("导入 .omninotes.zip")
            }, weighted().apply { marginStart = context.dp(10) })
        }, context.dp(8))
        if (state.notes.isEmpty()) {
            body.addView(hint("摘录会连同原图和页码一起保存，\n可导出为 Markdown。"), listParams())
            return
        }
        val notes = state.notes.asReversed()
        val sources = notes.map { note -> note.pin?.let { SourcePage(it) } ?: SourcePage(note.page) }
        body.addView(entries(active, sources, notes).apply {
            // Lets a drag on the list scroll the list rather than the pane around it.
            isNestedScrollingEnabled = true
        }, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = gap })
        item(context.row().apply {
            addView(context.action("复制纯文字", icon = R.drawable.ic_copy) {
                export(state.notes, NoteExport.CLIPBOARD)
            }.apply { describe("复制全部笔记到剪贴板，不含图片") }, weighted())
            addView(context.action("导出纯文字", icon = R.drawable.ic_export) {
                export(state.notes, NoteExport.LIGHT)
            }.apply { describe("导出 Markdown，不含图片") }, weighted().apply { marginStart = context.dp(10) })
        })
        item(context.action("导出 Markdown · ${state.notes.size} 条", icon = R.drawable.ic_export) {
            export(state.notes, NoteExport.FULL)
        }.apply { describe("导出 Markdown，内嵌全部原图") }, context.dp(8))
    }

    private fun entries(
        active: CoroutineScope,
        sources: List<SourcePage>,
        notes: List<Note>? = null,
        current: Int = -1,
        remove: ((SourcePage) -> Unit)? = null,
    ): ListView {
        return ListView(context).apply {
            divider = null
            dividerHeight = context.dp(4)
            isVerticalScrollBarEnabled = false
            selector = context.rounded(Glass.fill, 16)
            isFastScrollEnabled = sources.size > 20 && notes == null
            setRecyclerListener { (it as? Entry)?.loading?.cancel() }
            adapter = object : BaseAdapter() {
                override fun getCount() = sources.size
                override fun getItem(position: Int) = sources[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val row = convertView as? Entry ?: Entry(remove)
                    row.bind(active, sources[position], notes?.get(position)?.text, position == current)
                    return row
                }
            }
            setOnItemClickListener { _, _, position, _ -> jump(sources[position]) }
        }
    }

    private fun thumbnail() = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        val inset = context.dp(2)
        setPadding(inset, inset, inset, inset)
        background = context.rounded(0xFFF6F4EE.toInt(), 6)
    }

    private suspend fun ImageView.load(source: SourcePage) {
        try {
            setImageBitmap(document.image(source, 210))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            setImageDrawable(null)
        }
    }

    private inner class HitRow : LinearLayout(context) {
        private val place = context.label("", 13, Ink.muted, true)
        private val snippet = context.label("", 14).apply {
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(context.dp(4).toFloat(), 1f)
        }

        init {
            orientation = VERTICAL
            val inset = context.dp(12)
            setPadding(inset, inset, inset, inset)
            addView(place)
            item(snippet, context.dp(6))
        }

        fun bind(hit: SearchHit) {
            place.text = "第 ${hit.page + 1} 页" + if (hit.count > 1) " · ${hit.count} 处" else ""
            snippet.text = SpannableString(hit.snippet).apply {
                val end = hit.match.last + 1
                setSpan(BackgroundColorSpan(0x40FFFFFF), hit.match.first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), hit.match.first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    private inner class Entry(remove: ((SourcePage) -> Unit)?) : LinearLayout(context) {
        private val image = thumbnail()
        private val label = context.label("", 13, Ink.muted, true)
        private val description = context.label("", 14).apply {
            maxLines = 5
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(context.dp(4).toFloat(), 1f)
        }
        private var bound: SourcePage? = null
        private var boundNote: String? = null
        var loading: Job? = null

        init {
            gravity = Gravity.TOP
            val inset = context.dp(12)
            setPadding(inset, inset, inset, inset)
            addView(image, context.dp(60), context.dp(76))
            addView(context.column().apply {
                addView(label)
                item(description, context.dp(8))
            }, weighted().apply { marginStart = context.dp(14) })
            if (remove != null) {
                addView(context.iconAction(R.drawable.ic_trash, "移除书签", 40) { bound?.let(remove) }.apply {
                    // A focusable child would take the click away from its list row.
                    isFocusable = false
                })
            }
        }

        fun bind(active: CoroutineScope, source: SourcePage, note: String?, current: Boolean) {
            // Installing the thumbnail can trigger another layout for the same row.
            if (bound == source && boundNote == note && (loading?.isActive == true || image.drawable != null)) return
            loading?.cancel()
            bound = source
            boundNote = note
            image.setImageDrawable(null)
            background = context.rounded(if (current) Glass.active else 0, 18)
            label.text = if (note == null) "第 ${source.page + 1} 页" else source.caption
            description.text = note.orEmpty().unwrapped()
            loading = active.launch {
                if (note == null) description.text = document.text(source).title
                image.load(source)
            }
        }
    }
}
