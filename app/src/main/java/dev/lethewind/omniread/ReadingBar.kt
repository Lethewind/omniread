package dev.lethewind.omniread

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout

class ReadingBar(
    context: Context,
    book: Book,
    back: () -> Unit,
    mark: () -> Unit,
    list: () -> Unit,
    settings: () -> Unit,
) : LinearLayout(context) {
    private val location = context.label("", 13, Ink.muted, true).apply { gravity = Gravity.CENTER }
    private val line = ProgressLine(context)
    private val bookmark = context.iconAction(R.drawable.ic_bookmark, "加书签", 40, mark)
    private val bookmarks = context.action("", icon = R.drawable.ic_marks, tap = list)

    init {
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(context.dp(16), context.dp(6), context.dp(16), context.dp(2))
        addView(context.capsule().apply {
            addView(context.iconAction(R.drawable.ic_back, "返回书架", 40, back).apply { symbol(R.drawable.ic_back, rest = Ink.text) })
        })
        addView(context.label(book.title, 14, Ink.muted, bold = true).apply {
            ellipsize = TextUtils.TruncateAt.END
            maxLines = 1
        }, LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginStart = context.dp(14)
            marginEnd = context.dp(16)
        })
        addView(context.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            addView(location)
            addView(line, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
        }, LayoutParams(context.dp(64), WRAP_CONTENT).apply { marginEnd = context.dp(16) })
        addView(context.capsule().apply {
            bookmarks.background = context.surface(0)
            bookmarks.setPadding(context.dp(11), 0, context.dp(11), 0)
            bookmarks.minHeight = context.dp(40)
            bookmarks.minWidth = context.dp(40)
            addView(bookmark)
            addView(bookmarks)
            addView(context.iconAction(R.drawable.ic_settings, "伴读与翻译设置", 40, settings))
        })
    }

    fun update(progress: Progress) {
        location.text = if (progress.total == 0) "" else "${progress.page + 1} / ${progress.total}"
        line.fraction = progress.fraction
        val marked = progress.page in progress.bookmarks
        bookmark.describe(if (marked) "移除书签" else "加书签")
        bookmark.symbol(if (marked) R.drawable.ic_bookmark_on else R.drawable.ic_bookmark, marked)
        val count = progress.bookmarks.size
        bookmarks.text = if (count == 0) "" else "$count"
        bookmarks.compoundDrawablePadding = if (count == 0) 0 else context.dp(6)
        bookmarks.describe("书签列表，共 $count 处")
    }
}
