package dev.lethewind.omniread.study

import dev.lethewind.omniread.Note
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Progress
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.omnipack.Heading
import java.util.Base64
import kotlin.math.roundToInt

internal data class SourcePage(val page: Int, val region: Region = wholePage, val pin: Pin? = null) {
    constructor(pin: Pin) : this(pin.page, pin.region, pin)

    /** Short form for the interface. Exact coordinates stay in prompts and exports. */
    val caption get() = "第 ${page + 1} 页 · ${if (region == wholePage) "全页" else "选区"}"

    val label: String
        get() {
            val number = "第 ${page + 1} 页"
            if (region == wholePage) return "$number · 全页"
            fun percent(value: Float) = "${(value * 100).roundToInt()}%"
            return "$number · (${percent(region.left)}, ${percent(region.top)})" +
                " – (${percent(region.right)}, ${percent(region.bottom)})"
        }
}

/** Mutated only on the session's main thread. Publish fresh lists for each snapshot. */
internal class StudyNotes(progress: Progress, pageCount: Int) {
    var pins = progress.pins.filter { it.page in 0 until pageCount }
        .distinctBy { it.id }.take(MAX_PINS)
        private set
    var notes = progress.notes
        private set

    val full get() = pins.size >= MAX_PINS

    fun attach(pin: Pin): Boolean {
        if (full || pins.any { it.id == pin.id }) return false
        pins = pins + pin
        return true
    }

    fun dismiss(pin: Pin): Boolean {
        val next = pins.filterNot { it.id == pin.id }
        if (next.size == pins.size) return false
        pins = next
        return true
    }

    fun record(pin: Pin, text: String) {
        notes = notes + Note(pin.page, text.trim(), pin)
    }

    /** Notes are only ever appended, so the positions in [changed] stay valid while pictures are saved. */
    fun merge(changed: Map<Int, Note>, added: List<Note>) {
        notes = notes.mapIndexed { index, note -> changed[index] ?: note } + added
    }

    fun sourceFor(source: SourcePage): Pin? {
        fun matches(pin: Pin) = pin.page == source.page && pin.region == source.region
        return source.pin ?: pins.find(::matches) ?: notes.asReversed().firstNotNullOfOrNull {
            it.pin?.takeIf(::matches)
        }
    }

    companion object {
        const val MAX_PINS = 4
    }
}

internal enum class NoteExport { FULL, LIGHT, CLIPBOARD }

/** Stands in for the words of an excerpt that has none. */
internal const val IMAGE_EXCERPT = "图像摘录"

private fun plainTitle(title: String) =
    title.lineSequence().joinToString(" ").replace("<", "&lt;").replace(">", "&gt;")

private fun StringBuilder.quote(text: String) = text.lineSequence().forEach { appendLine("> $it".trimEnd()) }

/** [excerpt] is the text of the page under the note, [order] its position in reading order. */
internal data class NoteEntry(val note: Note, val excerpt: String = "", val order: Int = 0)

private fun flat(text: String) = text.filterNot { it.isWhitespace() }

/** [text] is what the page says there. A whole page is quoted only if the note itself is that text. */
internal fun noteEntry(note: Note, text: String, order: Int): NoteEntry {
    val whole = note.pin == null || note.pin.region == wholePage
    val excerpt = if (flat(text) == flat(note.text)) text else if (whole) "" else text.take(4_000)
    return NoteEntry(note, excerpt, order)
}

/**
 * By chapter, page and place on the page. Without an outline, by page alone. With [image] every
 * excerpt carries its original picture and the file is self-contained; without it, text only.
 */
internal suspend fun markdown(
    title: String, entries: List<NoteEntry>, chapters: List<Heading> = emptyList(), sha256: String = "",
    image: (suspend (Pin) -> ByteArray)? = null,
): String {
    val source = plainTitle(title)
    val headings = chapters.filterNot { it.title }.sortedWith(compareBy({ it.page }, { it.order }))
    val sorted = entries.sortedWith(compareBy({ it.note.page }, { it.order },
        { it.note.pin?.region?.top ?: 0f }, { it.note.pin?.region?.left ?: 0f }))
    val level = if (headings.isEmpty()) "##" else "###"
    return buildString {
        appendLine("# $source · 研读笔记")
        appendLine()
        appendLine("- 来源：《$source》")
        if (sha256.isNotEmpty()) appendLine("- 文档 SHA-256：`$sha256`")
        appendLine("- 批注：${entries.size} 条")
        var chapter = -2
        var page = -1
        sorted.forEachIndexed { index, entry ->
            val note = entry.note
            val at = headings.indexOfLast { it.page < note.page || it.page == note.page && it.order <= entry.order }
            if (headings.isNotEmpty() && at != chapter) {
                appendLine()
                appendLine("## ${if (at < 0) "章节之前" else plainTitle(headings[at].text)}")
                chapter = at
                page = -1
            }
            if (note.page != page) {
                appendLine()
                appendLine("$level 第 ${note.page + 1} 页 ${citation(note.page)}")
                page = note.page
            }
            appendLine()
            appendLine("$level# 批注 ${index + 1}")
            appendLine()
            append("来源：《$source》 · 第 ${note.page + 1} 页")
            val pin = note.pin
            if (pin != null) {
                val area = pin.region
                append(if (area == wholePage) " · 全页" else " · 框选")
                append("（原页左上至右下：${area.left}, ${area.top} → ${area.right}, ${area.bottom}）")
            }
            appendLine()
            val wordless = note.text.isBlank() || note.text == IMAGE_EXCERPT
            val quoted = entry.excerpt.isNotBlank() && flat(entry.excerpt) == flat(note.text)
            if (entry.excerpt.isNotBlank()) {
                appendLine()
                appendLine("**引文**")
                appendLine()
                quote(entry.excerpt.trim())
            }
            if (!quoted && !(wordless && entry.excerpt.isNotBlank())) {
                appendLine()
                appendLine(if (wordless) "**摘录**" else "**批注**")
                appendLine()
                quote(when {
                    !wordless -> note.text
                    pin == null -> "（无文字）"
                    image == null -> "$IMAGE_EXCERPT，图片见原页或完整导出"
                    else -> IMAGE_EXCERPT
                })
            }
            if (pin != null && image != null) {
                val bytes = image(pin)
                val type = when (bytes.firstOrNull()?.toInt()?.and(255)) {
                    0xff -> "jpeg"
                    0x52 -> "webp"
                    else -> "png"
                }
                appendLine()
                append("![第 ${pin.page + 1} 页摘录](data:image/$type;base64,")
                append(Base64.getEncoder().encodeToString(bytes))
                appendLine(")")
            }
        }
    }
}
