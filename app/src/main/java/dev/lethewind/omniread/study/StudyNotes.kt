package dev.lethewind.omniread.study

import dev.lethewind.omniread.Note
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Progress
import dev.lethewind.omniread.Region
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

/** Self-contained: every excerpt carries its original picture. */
internal suspend fun markdown(title: String, notes: List<Note>, image: suspend (Pin) -> ByteArray): String {
    val source = plainTitle(title)
    return buildString {
        appendLine("# $source · 研读笔记")
        notes.forEachIndexed { index, note ->
            appendLine()
            appendLine("## ${index + 1}. 第 ${note.page + 1} 页")
            appendLine()
            append("来源：《$source》 · 第 ${note.page + 1} 页")
            val pin = note.pin
            if (pin != null) {
                val area = pin.region
                append(if (area == wholePage) " · 全页" else " · 框选")
                append("（原页左上至右下：${area.left}, ${area.top} → ${area.right}, ${area.bottom}）")
            }
            appendLine()
            appendLine()
            quote(note.text)
            if (pin != null) {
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

/** Text only, grouped by page, for pasting into a knowledge base. */
internal fun lightMarkdown(title: String, notes: List<Note>): String = buildString {
    val source = plainTitle(title)
    appendLine("# $source · 研读笔记")
    appendLine()
    appendLine("来源：《$source》 · ${notes.size} 条")
    for ((page, entries) in notes.groupBy { it.page }.toSortedMap()) {
        appendLine()
        appendLine("## 第 ${page + 1} 页 ${citation(page)}")
        for (note in entries) {
            val origin = note.pin?.let { SourcePage(it) } ?: SourcePage(page)
            appendLine()
            appendLine("- 位置：${origin.label}")
            appendLine()
            quote(if (note.text == IMAGE_EXCERPT) "$IMAGE_EXCERPT，图片见原页或完整导出" else note.text)
        }
    }
}
