package dev.lethewind.omniread

import android.content.Context
import android.graphics.Bitmap
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import dev.lethewind.omniread.library.ShelfFilter
import dev.lethewind.omniread.library.ShelfSort
import dev.lethewind.omniread.library.arrange
import dev.lethewind.omniread.library.format
import dev.lethewind.omniread.library.percent
import dev.lethewind.omniread.panels.readPreview
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Place(val title: String, @DrawableRes val icon: Int) {
    LIBRARY("书库", R.drawable.ic_library), SOURCES("局域网书源", R.drawable.ic_network),
    SAMPLES("示例书目", R.drawable.ic_sample), NOTES("摘录笔记", R.drawable.ic_notes),
}

class Shelf(
    context: Context,
    private val library: Library,
    private val scope: CoroutineScope,
    private val dialogs: DeskDialogs,
    private val import: () -> Unit,
    private val open: (Book, Int?) -> Unit,
    private val reorder: (ShelfSort) -> Unit,
) : FrameLayout(context) {
    private class Excerpt(val book: Book, val note: Note)

    private var section = Place.LIBRARY
    private var filter = ShelfFilter.ALL
    private var books = emptyList<Book>()
    private var state = ShelfState()
    private var items = emptyList<Book>()
    private var excerpts = emptyList<Excerpt>()
    private var layoutKind: Pair<Boolean, Boolean>? = null
    private var preferences: View? = null
    private val covers = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val menu = mutableMapOf<Place, NavItem>()
    private val chips = mutableMapOf<ShelfFilter, TextView>()
    private val heading = context.label("", 30, bold = true)
    private val summary = context.label("", 14, Ink.muted)
    private val importing = context.action("导入图书", primary = true, icon = R.drawable.ic_plus, tap = import)
    private val manage = context.action("管理", icon = R.drawable.ic_trash) {
        dialogs.manage(books.filterNot { it.sample })
    }
    private val adding = context.action("添加书源", primary = true, icon = R.drawable.ic_plus) { dialogs.edit(null) }
    private val hero = Hero()
    private val grid = GridView(context)
    private val empty = context.label("正在载入书架…", 16, Ink.muted).apply {
        gravity = Gravity.CENTER
        setLineSpacing(context.dp(6).toFloat(), 1f)
    }
    private val wall = GridView(context)
    private val sources = context.column()
    private val filters = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(context.row().apply {
            for (entry in ShelfFilter.entries) {
                val chip = context.action(entry.title) { show(section, entry) }.apply {
                    minHeight = context.dp(44)
                    textSize = 13f
                }
                chips[entry] = chip
                append(chip, 2)
            }
        })
    }
    // One large target that steps through the orders: easier to hit with a ray than a small menu.
    private val sorting = context.action("") { reorder(state.shelfSort.next) }.apply {
        minHeight = context.dp(44)
        textSize = 13f
    }
    private val tools = context.row().apply {
        addView(filters, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        append(sorting)
    }
    private val tiles = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            ((convertView as? BookTile) ?: BookTile()).apply { bind(items[position]) }
    }
    private val cards = object : BaseAdapter() {
        override fun getCount() = excerpts.size
        override fun getItem(position: Int) = excerpts[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            ((convertView as? ExcerptCard) ?: ExcerptCard()).apply { bind(excerpts[position]) }
    }

    init {
        background = Room.hall()
        fun GridView.style(width: Int, gapX: Int, gapY: Int) {
            columnWidth = context.dp(width)
            numColumns = GridView.AUTO_FIT
            horizontalSpacing = context.dp(gapX)
            verticalSpacing = context.dp(gapY)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            selector = context.rounded(Glass.fill, 22)
            setPadding(0, context.dp(4), 0, context.dp(28))
        }
        grid.style(232, 44, 30)
        grid.adapter = tiles
        grid.setOnItemClickListener { _, _, index, _ -> open(items[index], null) }
        grid.setOnItemLongClickListener { _, _, index, _ ->
            val book = items[index]
            if (!book.sample) dialogs.remove(book)
            !book.sample
        }
        wall.style(400, 18, 18)
        wall.adapter = cards
        wall.setOnItemClickListener { _, _, index, _ -> open(excerpts[index].book, excerpts[index].note.page) }
    }

    fun display(all: List<Book>, snapshot: ShelfState) {
        books = all.sortedByDescending { snapshot.reading(it.id).updated }
        state = snapshot
        excerpts = books.flatMap { book -> snapshot.reading(book.id).notes.asReversed().map { Excerpt(book, it) } }
        show(section, filter)
    }

    private fun show(next: Place, chosen: ShelfFilter) {
        section = next
        filter = chosen
        heading.text = next.title
        menu.forEach { (entry, item) ->
            item.select(entry == next)
            item.count(when (entry) {
                Place.LIBRARY -> books.size
                Place.SOURCES -> state.sources.size
                Place.SAMPLES -> books.count { it.sample }
                Place.NOTES -> excerpts.size
            })
        }
        chips.forEach { (entry, chip) -> chip.select(entry == chosen) }
        preferences?.contentDescription = "设置，当前引擎：${state.endpoint.engine.title}"
        items = when {
            next == Place.SAMPLES -> books.filter { it.sample }
            next != Place.LIBRARY -> emptyList()
            else -> arrange(books, chosen, state.shelfSort, state::reading)
        }
        sorting.text = "排序：${state.shelfSort.title}"
        sorting.contentDescription = "按${state.shelfSort.title}排序，点按改为按${state.shelfSort.next.title}"
        val started = books.count { state.reading(it.id).updated > 0 }
        summary.text = when (next) {
            Place.LIBRARY -> if (started == 0) "${books.size} 本图书" else "${books.size} 本图书，读过 $started 本"
            Place.SOURCES -> "HTTP 目录、WebDAV 与 OPDS，下载后可离线阅读"
            Place.SAMPLES -> "随应用附带的原创漫画与论文，无需网络"
            Place.NOTES -> if (excerpts.isEmpty()) "论文中的笔记与摘录会汇集到这里" else "${excerpts.size} 条，点选回到原页"
        }
        val shelving = next == Place.LIBRARY || next == Place.SAMPLES
        empty.text = when {
            next == Place.NOTES -> "还没有摘录\n阅读论文时，在「笔记」中保存想法或框选内容"
            chosen == ShelfFilter.RECENT -> "打开一本书后，可以在这里继续阅读"
            chosen == ShelfFilter.PACKS -> "导入 .omnipack 论文包后，可以在这里找到"
            chosen == ShelfFilter.MARKED -> "阅读时点「加书签」，在这里找回标记的图书"
            else -> "暂无图书\n导入本地文件，或连接局域网书源"
        }
        tools.visibility = if (next == Place.LIBRARY) VISIBLE else GONE
        importing.visibility = if (shelving) VISIBLE else GONE
        manage.visibility = if (next == Place.LIBRARY && books.any { !it.sample }) VISIBLE else GONE
        adding.visibility = if (next == Place.SOURCES) VISIBLE else GONE
        grid.visibility = if (shelving && items.isNotEmpty()) VISIBLE else GONE
        wall.visibility = if (next == Place.NOTES && excerpts.isNotEmpty()) VISIBLE else GONE
        (sources.parent as? View)?.visibility = if (next == Place.SOURCES) VISIBLE else GONE
        empty.visibility = if ((shelving && items.isEmpty()) || (next == Place.NOTES && excerpts.isEmpty())) VISIBLE else GONE
        val recent = books.firstOrNull { it.damage == null }?.takeIf { state.reading(it.id).updated > 0 }
        val spacious = layoutKind?.second == true
        hero.visibility = if (spacious && recent != null && next == Place.LIBRARY && chosen == ShelfFilter.ALL) VISIBLE else GONE
        if (hero.visibility == VISIBLE && recent != null) hero.bind(recent)
        if (next == Place.SOURCES) listSources()
        tiles.notifyDataSetChanged()
        cards.notifyDataSetChanged()
        grid.setSelection(0)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val next = (w < context.dp(960)) to (h >= context.dp(640) && w >= context.dp(620))
        if (layoutKind == next) return
        layoutKind = next
        post { build(next.first) }
    }

    private fun build(narrow: Boolean) = with(context) {
        val scroller = (sources.parent as? ScrollView) ?: ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(sources)
        }
        listOf(grid, wall, scroller, empty, heading, summary, importing, manage, adding, tools, hero)
            .forEach { (it.parent as? ViewGroup)?.removeView(it) }
        removeAllViews()
        menu.clear()
        val body = row()
        // Shadows and the glow of the shelf reach beyond their own views.
        body.clipChildren = false
        val margin = dp(if (narrow) 12 else 24)
        body.addView(rail(narrow), LinearLayout.LayoutParams(dp(if (narrow) 64 else 92), WRAP_CONTENT).apply {
            setMargins(margin, margin, 0, margin)
        })
        val inset = dp(if (narrow) 20 else 44)
        val main = column().apply {
            clipChildren = false
            clipToPadding = false
            setPadding(inset, dp(if (narrow) 20 else 36), inset, 0)
        }
        main.addView(row().apply {
            addView(column().apply {
                addView(heading)
                summary.maxLines = 1
                summary.ellipsize = TextUtils.TruncateAt.END
                addView(summary, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(manage)
            append(importing, 10)
            addView(adding)
        }, MATCH_PARENT, WRAP_CONTENT)
        fun section(view: View, height: Int = WRAP_CONTENT) =
            main.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, height).apply { topMargin = dp(if (narrow) 14 else 24) })
        section(hero, dp(212))
        section(tools)
        section(FrameLayout(context).apply {
            addView(grid)
            addView(wall)
            addView(scroller)
            addView(empty)
        }, MATCH_PARENT)
        body.addView(main, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        addView(body)
        if (books.isNotEmpty()) show(section, filter)
    }

    /** A slim floating rail. Its height follows its content, so the room stays visible around it. */
    private fun rail(narrow: Boolean) = with(context) {
        column().apply {
            background = glass(32, 0x8C1E1F22.toInt(), 22)
            val side = dp(if (narrow) 6 else 8)
            setPadding(side, side, side, side)
            fun add(item: NavItem) =
                addView(item, LinearLayout.LayoutParams(MATCH_PARENT, dp(if (narrow) 52 else 68)).apply { bottomMargin = dp(2) })
            for (entry in Place.entries) {
                val item = NavItem(entry.title, entry.icon, narrow) { show(entry, ShelfFilter.ALL) }
                menu[entry] = item
                add(item)
            }
            addView(divider(), LinearLayout.LayoutParams(dp(28), dp(1)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(8)
                bottomMargin = dp(10)
            })
            add(NavItem("设置", R.drawable.ic_settings, narrow, dialogs::settings).also { preferences = it })
        }
    }

    private inner class NavItem(
        private val title: String, @DrawableRes private val image: Int, narrow: Boolean, tap: () -> Unit,
    ) : LinearLayout(context) {
        private val glyph = ImageView(context)
        private val name = context.label(title, 11, Ink.muted, true)

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            isFocusable = true
            contentDescription = title
            setOnClickListener { tap() }
            addView(glyph, context.dp(22), context.dp(22))
            if (narrow) tooltipText = title
            else addView(name, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(7) })
            select(false)
        }

        fun select(active: Boolean) {
            isSelected = active
            val color = if (active) Ink.accent else Ink.muted
            name.setTextColor(color)
            glyph.setImageDrawable(context.icon(image, color, 22))
            background = context.surface(if (active) Glass.active else 0, 24)
        }

        fun count(value: Int) {
            contentDescription = if (value == 0) title else "$title，$value 项"
        }
    }

    private fun listSources() = with(sources) {
        removeAllViews()
        for (source in state.sources) stack(context.row().apply {
            background = context.glass(20)
            setPadding(context.dp(20), context.dp(16), context.dp(14), context.dp(16))
            addView(View(context).apply { background = context.icon(R.drawable.ic_network, Ink.muted, 24) }, context.dp(24), context.dp(24))
            addView(context.column().apply {
                addView(context.label(source.name, 17, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(context.label("${source.protocol.title} · ${source.url}", 13, Ink.muted).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, context.dp(7), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(16)
                marginEnd = context.dp(16)
            })
            append(context.action("浏览") { dialogs.browse(source) })
            append(context.iconAction(R.drawable.ic_edit, "编辑 ${source.name}") { dialogs.edit(source) }, 4)
            append(context.iconAction(R.drawable.ic_trash, "移除 ${source.name}") { dialogs.remove(source) }, 4)
        }, 12)
        if (state.sources.isEmpty()) {
            val detail = mapOf(
                Protocol.HTTP to "浏览静态文件目录，适合电脑或 NAS 临时共享的文件夹。",
                Protocol.WEBDAV to "连接支持 WebDAV 的 NAS 与网盘，可填写用户名和密码。",
                Protocol.OPDS to "订阅电子书目录，兼容常见书库软件提供的 OPDS 地址。",
            )
            for ((protocol, text) in detail) {
                stack(context.option(R.drawable.ic_network, protocol.title, text) { dialogs.edit(null, protocol) }, 12)
            }
        }
        setPadding(0, context.dp(4), 0, context.dp(28))
    }

    private fun position(progress: Progress) =
        if (progress.total == 0) "未读" else "第 ${progress.page + 1} / ${progress.total} 页"

    private fun loadCover(book: Book, image: ImageView, current: () -> String?, done: (Bitmap) -> Unit = {}): Job? {
        val cached = covers.get(book.id)
        if (cached != null) {
            image.setImageBitmap(cached)
            done(cached)
            return null
        }
        image.setImageDrawable(null)
        return scope.launch {
            try {
                val cover = library.cover(book, 800)
                covers.put(book.id, cover)
                if (current() == book.id) {
                    image.setImageBitmap(cover)
                    done(cover)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (current() == book.id) image.setImageResource(R.drawable.ic_library)
            }
        }
    }

    private inner class Hero : LinearLayout(context) {
        private val image = CoverView(context)
        private val title = context.label("", 26, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val detail = context.label("", 14, Ink.muted)
        private val line = ProgressLine(context)
        private val resume = context.action("继续阅读", primary = true) { book?.let { open(it, null) } }
        private var book: Book? = null
        private var pending: Job? = null

        init {
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            background = context.glass(32, depth = 0)
            setPadding(context.dp(28), context.dp(14), context.dp(36), context.dp(2))
            isFocusable = true
            setOnClickListener { resume.performClick() }
            addView(image, context.dp(139), MATCH_PARENT)
            addView(context.column().apply {
                clipChildren = false
                addView(title)
                stack(detail, 12)
                addView(line, LayoutParams(context.dp(300), WRAP_CONTENT).apply { topMargin = context.dp(20) })
            }, LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(28)
                marginEnd = context.dp(32)
                bottomMargin = context.dp(12)
            })
            addView(resume, LayoutParams(context.dp(124), context.dp(46)).apply { bottomMargin = context.dp(12) })
        }

        fun bind(next: Book) {
            val progress = state.reading(next.id)
            title.text = next.title
            detail.text = "${next.kind.title} · ${position(progress)}"
            line.fraction = progress.fraction
            contentDescription = "继续阅读 ${next.title}"
            if (book?.id == next.id && image.drawable != null) return
            pending?.cancel()
            book = next
            image.kind = next.kind
            background = context.glass(32)
            pending = loadCover(next, image, { book?.id }) {
                background = Frost(it, context.dp(32).toFloat(), context.glass(32))
            }
        }
    }

    private inner class BookTile : LinearLayout(context) {
        private val poster = FrameLayout(context)
        private val image = CoverView(context)
        private val title = context.label("", 15, bold = true)
        private val detail = context.label("", 13, Ink.muted)
        private val marks = context.label("", 13, Ink.muted)
        private val line = ProgressLine(context)
        private var current: String? = null
        private var pending: Job? = null

        init {
            orientation = VERTICAL
            poster.addView(image)
            clipChildren = false
            poster.clipChildren = false
            addView(poster, MATCH_PARENT, context.dp(260))
            title.maxLines = 2
            title.ellipsize = TextUtils.TruncateAt.END
            // Explicit line heights align Latin and CJK captions across the wall.
            title.lineHeight = context.dp(22)
            for (view in listOf(detail, marks)) {
                view.lineHeight = context.dp(20)
                view.maxLines = 1
                view.ellipsize = TextUtils.TruncateAt.END
            }
            val side = context.dp(8)
            fun text(view: View, top: Int, height: Int = WRAP_CONTENT) =
                addView(view, LayoutParams(MATCH_PARENT, height).apply { setMargins(side, context.dp(top), side, 0) })
            text(title, 0)
            text(detail, 2)
            text(marks, 2)
            text(line, 6)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // The cover itself is 3:4. Its shadow needs a little room on every side.
            val width = MeasureSpec.getSize(widthMeasureSpec) - context.dp(CoverView.WIDTH)
            val available = grid.measuredHeight - context.dp(118)
            val limit = if (layoutKind?.first == true) context.dp(300) else context.dp(465)
            val maxHeight = if (available > 0) available.coerceIn(context.dp(180), limit) else limit
            val height = minOf((width * 4f / 3).roundToInt() + context.dp(CoverView.HEIGHT), maxHeight)
            val params = poster.layoutParams as LayoutParams
            params.height = height
            params.width = ((height - context.dp(CoverView.HEIGHT)) * .75f).roundToInt() + context.dp(CoverView.WIDTH)
            params.gravity = Gravity.START
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        fun bind(book: Book) {
            val progress = state.reading(book.id)
            title.text = book.title
            val place = if (progress.total == 0 && book.pageCount > 0) "未读 · ${book.pageCount} 页" else position(progress)
            val percent = progress.percent()?.let { "$it%" }
            detail.text = listOfNotNull(book.format, book.damage?.title ?: percent, place.takeIf { book.damage == null })
                .joinToString(" · ")
            detail.setTextColor(if (book.damage == null) Ink.muted else Ink.alert)
            marks.text = listOfNotNull(
                progress.notes.size.takeIf { it > 0 }?.let { "$it 条批注" },
                progress.bookmarks.size.takeIf { it > 0 }?.let { "$it 个书签" },
            ).joinToString(" · ")
            line.fraction = progress.fraction
            line.visibility = if (progress.total == 0) INVISIBLE else VISIBLE
            contentDescription = listOfNotNull("${book.kind.title} ${book.title}", book.damage?.title, place, percent,
                marks.text.takeIf { it.isNotEmpty() }).joinToString("，")
            if (current == book.id && (image.drawable != null || pending?.isActive == true)) return
            pending?.cancel()
            current = book.id
            image.kind = book.kind
            pending = loadCover(book, image, { current })
        }
    }

    private inner class ExcerptCard : LinearLayout(context) {
        private val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            val inset = context.dp(6)
            setPadding(inset, inset, inset, inset)
        }
        private val quote = context.label("", 15).apply {
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.TOP
            setLineSpacing(context.dp(5).toFloat(), 1f)
        }
        private val origin = context.label("", 13, Ink.muted).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private var pending: Job? = null

        init {
            background = context.glass(20)
            val inset = context.dp(16)
            setPadding(inset, inset, inset, inset)
            image.background = context.rounded(0xFFF6F4EE.toInt(), 12)
            addView(image, context.dp(112), MATCH_PARENT)
            addView(context.column().apply {
                addView(quote, LayoutParams(MATCH_PARENT, 0, 1f))
                addView(origin, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
            }, LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = inset })
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(context.dp(172), MeasureSpec.EXACTLY))

        fun bind(excerpt: Excerpt) {
            quote.text = excerpt.note.text.unwrapped()
            origin.text = "第 ${excerpt.note.page + 1} 页 · ${excerpt.book.title}"
            pending?.cancel()
            image.setImageDrawable(null)
            val pin = excerpt.note.pin
            image.visibility = if (pin == null) GONE else VISIBLE
            if (pin != null) pending = scope.launch {
                val folder = context.studyDirectory(excerpt.book)
                image.setImageBitmap(withContext(Dispatchers.IO) { readPreview(folder, pin.image) })
            }
        }
    }
}

private val wrappedLine = Regex("(?<=[A-Za-z0-9,;])[ \\t]*\\r?\\n(?=[a-z])")
private val blankLines = Regex("\\s*\\n\\s*")

/** Extracted text breaks at every printed line. Flow it again for a short quotation. */
internal fun String.unwrapped() = replace(wrappedLine, " ").replace(blankLines, "\n")

private val Kind.title get() = if (this == Kind.COMIC) "漫画" else "论文与文档"
