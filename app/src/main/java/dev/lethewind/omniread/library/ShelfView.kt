package dev.lethewind.omniread.library

import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Kind
import dev.lethewind.omniread.Progress
import kotlinx.serialization.Serializable

internal enum class ShelfFilter(val title: String) {
    ALL("全部"), RECENT("最近阅读"), COMICS("漫画"), PAPERS("论文与文档"), PACKS("论文包"), MARKED("我的书签");

    fun accepts(book: Book, progress: Progress) = when (this) {
        ALL -> true
        RECENT -> progress.updated > 0
        COMICS -> book.kind == Kind.COMIC
        PAPERS -> book.kind == Kind.PDF
        PACKS -> book.pack
        MARKED -> progress.bookmarks.isNotEmpty()
    }
}

@Serializable
enum class ShelfSort(val title: String) {
    RECENT("最近阅读"), TITLE("标题"), FORMAT("格式");

    val next get() = entries[(ordinal + 1) % entries.size]
}

internal val Book.format get() = when {
    kind == Kind.COMIC -> "漫画"
    pack -> "论文包"
    else -> "PDF"
}

/** Total orders: equal titles fall back to the id, so the shelf never reshuffles between visits. */
internal fun arrange(
    books: List<Book>, filter: ShelfFilter, sort: ShelfSort, reading: (String) -> Progress,
): List<Book> {
    val title = compareBy<Book, String>(naturalOrder) { it.title }.thenBy { it.id }
    val order = when (sort) {
        // Unread books keep the samples first, as the library lists them.
        ShelfSort.RECENT -> compareByDescending<Book> { reading(it.id).updated }
            .thenByDescending { it.sample }.then(title)
        ShelfSort.TITLE -> title
        ShelfSort.FORMAT -> compareBy<Book> { if (it.kind == Kind.COMIC) 2 else if (it.pack) 0 else 1 }.then(title)
    }
    return books.filter { filter.accepts(it, reading(it.id)) }.sortedWith(order)
}

/** Null before the first visit. Only the last page counts as finished. */
internal fun Progress.percent(): Int? {
    if (total <= 0) return null
    val read = (page + 1).coerceIn(1, total)
    return if (read == total) 100 else (read * 100L / total).toInt().coerceAtLeast(1)
}
