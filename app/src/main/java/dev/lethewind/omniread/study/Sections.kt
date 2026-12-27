package dev.lethewind.omniread.study

import java.util.Locale
import kotlin.math.ln
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class Section(val page: Int, val part: Int, val text: String)

private fun PageText.sections(page: Int): List<Section> {
    val body = if (title.isBlank() || text.startsWith(title)) text else "$title · $text"
    val sections = mutableListOf<Section>()
    var start = 0
    while (start < body.length) {
        var end = minOf(start + 1200, body.length)
        if (end < body.length) {
            val split = body.lastIndexOfAny(charArrayOf('\n', '。', '.', '！', '？'), end - 1)
            if (split > start + 600) end = split + 1
            if (body[end - 1].isHighSurrogate()) end--
        }
        val section = body.substring(start, end).trim()
        if (section.isNotBlank()) sections += Section(page, sections.size + 1, section)
        start = end
    }
    return sections
}

/** BM25 over page-bounded sections. Keep only query term frequencies, never a full vocabulary. */
internal suspend fun readingContext(
    source: SourcePage,
    article: PageText,
    keywords: Set<String>,
    count: Int,
    pageAt: suspend (Int) -> PageText,
): List<Section> {
    val current = article.sections(source.page)
    if (keywords.isEmpty() || source.region != wholePage) return current.take(6)
    val query = keywords.take(32)
    val documentFrequency = IntArray(query.size)
    val matches = mutableListOf<Pair<Section, IntArray>>()
    var sections = 0
    var length = 0
    fun index(section: Section) {
        val body = section.text.lowercase(Locale.ROOT)
        sections++
        length += body.length
        val frequency = IntArray(query.size)
        for ((i, word) in query.withIndex()) {
            var start = body.indexOf(word)
            while (start >= 0) {
                frequency[i]++
                start = body.indexOf(word, start + word.length)
            }
            if (frequency[i] > 0) documentFrequency[i]++
        }
        if (frequency.any { it > 0 }) matches += section to frequency
    }
    current.forEach(::index)
    for (page in 0 until count) {
        currentCoroutineContext().ensureActive()
        if (length >= 4_000_000) break
        if (page != source.page) pageAt(page).sections(page).forEach(::index)
    }
    if (matches.isEmpty()) return current.take(6)
    val meanLength = length.toDouble() / sections
    val idf = documentFrequency.map { ln(1.0 + (sections - it + .5) / (it + .5)) }
    val ranked = matches.map { (section, frequency) ->
        val norm = 1.2 * (.25 + .75 * section.text.length / meanLength)
        val score = frequency.indices.sumOf { i -> idf[i] * frequency[i] * 2.2 / (frequency[i] + norm) }
        section to score
    }.sortedByDescending { it.second }.map { it.first }
    return (current.take(1) + ranked.take(6) + current.take(3)).distinct().take(7)
}

internal fun citation(page: Int) = "[P." + (page + 1) + "]"

private val pageMarker = Regex("""\[\s*[Pp]\.\s*(\d+)\s*]""")

internal data class CompanionReply(val text: String, val pages: List<Int>)

/** Only evidence included in this request may become a navigation target. */
internal fun citedReply(answer: String, source: Int, evidence: Set<Int>): CompanionReply {
    val pages = linkedSetOf<Int>()
    val clean = pageMarker.replace(answer) { match ->
        val page = match.groupValues[1].toIntOrNull()?.minus(1)
        if (page != null && page in evidence) {
            pages += page
            citation(page)
        } else ""
    }.trim()
    if (pages.isEmpty()) pages += source
    return CompanionReply(clean, pages.toList())
}
