package dev.lethewind.omniread.study

import android.content.Context
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class StudySidebar(
    context: Context,
    private val scope: CoroutineScope,
    private val session: ReaderSession,
    private val document: StudyDocument,
    private val state: StudyNotes,
    private val pageCount: Int,
    private val jump: (SourcePage) -> Unit,
    private val record: (SourcePage, String?, () -> Unit) -> Unit,
    private val export: (List<Note>) -> Unit,
) : LinearLayout(context) {
    private val gap = context.dp(12)
    private var pane: CoroutineScope? = null
    var source: SourcePage? = null
        private set

    init {
        orientation = VERTICAL
        val inset = context.dp(22)
        setPadding(inset, context.dp(16), inset, inset)
        background = context.glass(30, 0xF21A1B1E.toInt(), 22)
        visibility = GONE
    }

    fun hide() {
        pane?.cancel()
        pane = null
        source = null
        if (hasFocus()) context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
        removeAllViews()
        visibility = GONE
    }

    private enum class Tab(val title: String, val icon: Int) {
        COMPANION("伴读", R.drawable.ic_spark), NOTES("笔记", R.drawable.ic_notes)
    }

    private fun open(target: SourcePage? = null, tab: Tab? = null): CoroutineScope {
        hide()
        source = target
        val active = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext[Job]))
        pane = active
        visibility = VISIBLE
        addView(context.row().apply {
            if (tab == null || target == null) {
                addView(context.label("目录与缩略图", 19, bold = true), weighted())
            } else {
                addView(context.row().apply {
                    val inset = context.dp(3)
                    setPadding(inset, inset, inset, inset)
                    background = context.rounded(Glass.well, PILL)
                    for (entry in Tab.entries) {
                        addView(context.action(entry.title) {
                            if (entry != tab) {
                                if (entry == Tab.NOTES) notes(target) else companion(target)
                            }
                        }.apply {
                            minHeight = context.dp(40)
                            select(entry == tab)
                            glyph(entry.icon, if (entry == tab) Ink.accent else Ink.muted, 17)
                        })
                    }
                })
                addView(View(context), LayoutParams(0, 1, 1f))
            }
            addView(context.iconAction(R.drawable.ic_close, "关闭", tap = ::hide))
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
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

    fun contents(current: Int) {
        val active = open()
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
        addView(entries(active, null, current = current).apply { setSelection(current) }, listParams())
    }

    private fun listParams() = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = gap }

    fun companion(source: SourcePage) {
        val active = open(source, Tab.COMPANION)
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
                            export(listOf(Note(source.page, note, source.pin)))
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
        val active = open(source, Tab.NOTES)
        item(sourceHeader(active, source))
        val editor = input("记录想法…").apply {
            minLines = 2
            gravity = Gravity.TOP
        }
        item(editor)
        item(context.row().apply {
            addView(context.action("摘录", icon = R.drawable.ic_quote) {
                record(source, null) { if (active.isActive) notes(source) }
            }, weighted())
            addView(context.action("保存笔记", true, R.drawable.ic_check) {
                val text = editor.text.toString().trim()
                if (text.isBlank()) session.message("请输入笔记内容")
                else record(source, text) { if (active.isActive) notes(source) }
            }, weighted().apply { marginStart = context.dp(10) })
        })
        if (state.notes.isEmpty()) {
            addView(context.label("摘录会连同原图和页码一起保存，\n可导出为 Markdown。", 14, Ink.muted).apply {
                gravity = Gravity.CENTER
                setLineSpacing(context.dp(5).toFloat(), 1f)
            }, listParams())
            return
        }
        addView(entries(active, state.notes.asReversed()), listParams())
        item(context.action("导出 Markdown · ${state.notes.size} 条", icon = R.drawable.ic_export) { export(state.notes) })
    }

    private fun entries(active: CoroutineScope, notes: List<Note>?, current: Int = -1): ListView {
        fun source(index: Int): SourcePage {
            val note = notes?.get(index) ?: return SourcePage(index)
            return note.pin?.let { SourcePage(it) } ?: SourcePage(note.page)
        }
        return ListView(context).apply {
            divider = null
            dividerHeight = context.dp(4)
            isVerticalScrollBarEnabled = false
            selector = context.rounded(Glass.fill, 16)
            isFastScrollEnabled = notes == null && pageCount > 20
            setRecyclerListener { (it as? Entry)?.loading?.cancel() }
            adapter = object : BaseAdapter() {
                override fun getCount() = notes?.size ?: pageCount
                override fun getItem(position: Int) = source(position)
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val row = convertView as? Entry ?: Entry()
                    row.bind(active, source(position), notes?.get(position)?.text, position == current)
                    return row
                }
            }
            setOnItemClickListener { _, _, position, _ -> jump(source(position)) }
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

    private inner class Entry : LinearLayout(context) {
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
