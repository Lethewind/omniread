package dev.lethewind.omniread.study

import dev.lethewind.omniread.Region
import java.text.Normalizer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One entry per page, quoting one of its matches. [match] locates it inside [snippet]. */
internal data class SearchHit(val page: Int, val count: Int, val snippet: String, val match: IntRange)

/** [unreadable] counts pages without any text, which a search can say nothing about. */
internal data class SearchResult(val query: String, val hits: List<SearchHit>, val unreadable: Int, val pages: Int) {
    val summary: String
        get() {
            val skipped = if (unreadable == 0) "" else " · $unreadable 页没有文字，未检索"
            return when {
                unreadable == pages -> "没有可检索的文字，这可能是扫描文档"
                hits.isEmpty() -> "没有找到「$query」$skipped"
                else -> "${hits.size} 页 · 共 ${hits.sumOf { it.count }} 处$skipped"
            }
        }
}

private const val MAX_QUERY = 64
// PDFium marks a hyphen at the end of a line with a control character or a noncharacter.
private const val HYPHEN = "[-\\u00AD\\u0002\\uFFFE]"
private val hyphenBreak = Regex("$HYPHEN\\s*\\n\\s*(?=[a-z])|[\\u00AD\\u0002\\uFFFE]")
private val blank = Regex("\\s+")

// Ligatures and full-width letters read the same as their plain forms.
private fun plain(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC)

/** Case-insensitive, and blind to the places where the printed line happens to break. */
internal fun searchPattern(query: String): Regex? {
    val term = plain(query).trim().take(MAX_QUERY)
    if (term.isEmpty()) return null
    fun latin(char: Char) = char.code < 0x250 && char.isLetterOrDigit()
    val pattern = buildString {
        for ((index, char) in term.withIndex()) {
            if (char.isWhitespace()) {
                if (!term[index - 1].isWhitespace()) append("\\s+")
                continue
            }
            val previous = term.getOrNull(index - 1)
            if (previous != null && !previous.isWhitespace() && !char.isLowSurrogate()) {
                // Two Latin words on adjacent lines stay two words unless a hyphen joins them.
                append(if (latin(previous) && latin(char)) "(?:$HYPHEN\\s*\\n\\s*|[\\u00AD\\u0002\\uFFFE])?"
                    else "(?:\\s*\\n\\s*)?")
            }
            if (char.isLetterOrDigit() || char.isSurrogate()) append(char) else append("\\x{${char.code.toString(16)}}")
        }
    }
    return Regex(pattern, RegexOption.IGNORE_CASE)
}

private const val MAX_PLACES = 24

/** Boxes of the printed lines that hold a match. A match broken over two lines marks both. */
internal fun matchedRegions(query: String, lines: List<Pair<String, Region>>): List<Region> {
    val pattern = searchPattern(query) ?: return emptyList()
    val starts = IntArray(lines.size)
    val text = buildString {
        for ((index, line) in lines.withIndex()) {
            if (index > 0) append('\n')
            starts[index] = length
            append(plain(line.first))
        }
    }
    val found = linkedSetOf<Region>()
    for (match in pattern.findAll(text)) {
        for (index in lines.indices) {
            val end = if (index + 1 < lines.size) starts[index + 1] - 1 else text.length
            if (starts[index] <= match.range.last && end > match.range.first) found += lines[index].second
        }
        if (found.size >= MAX_PLACES) break
    }
    return found.take(MAX_PLACES)
}

private fun hit(page: Int, count: Int, text: String, match: IntRange): SearchHit {
    fun tidy(part: String) = part.replace(hyphenBreak, "").replace(blank, " ")
    val before = tidy(text.substring(0, match.first)).trimStart().let {
        if (it.length > 32) "…" + it.takeLast(32).trimStart() else it
    }
    val found = tidy(text.substring(match))
    val after = tidy(text.substring(match.last + 1)).trimEnd().let {
        if (it.length > 64) it.take(64).trimEnd() + "…" else it
    }
    return SearchHit(page, count, before + found + after, before.length until before.length + found.length)
}

internal suspend fun searchPages(query: String, count: Int, pageAt: suspend (Int) -> PageText): SearchResult {
    val pattern = searchPattern(query)
    val hits = mutableListOf<SearchHit>()
    var unreadable = 0
    if (pattern != null) for (page in 0 until count) {
        currentCoroutineContext().ensureActive()
        val text = plain(pageAt(page).text)
        if (text.isBlank()) {
            unreadable++
            continue
        }
        val matches = pattern.findAll(text).toList()
        if (matches.isEmpty()) continue
        // The first line is usually a running header, which would quote the same words on every page.
        val body = text.indexOf('\n')
        val quoted = matches.firstOrNull { it.range.first > body } ?: matches.first()
        hits += hit(page, matches.size, text, quoted.range)
    }
    return SearchResult(query.trim(), hits, unreadable, count)
}
