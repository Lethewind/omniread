package dev.lethewind.omniread.omnipack

import dev.lethewind.omniread.Region

internal data class Heading(val page: Int, val region: Region, val text: String, val title: Boolean, val order: Int = 0)

/** Where a source_ref of the knowledge brief lands. [region] is null when the block does not exist. */
internal data class Citation(val ref: OmniPack.Ref, val region: Region?, val excerpt: String)

/** Text, outline and citations derived from the verified layout. */
internal object PackText {
    private const val COVERAGE = 0.65f - 1e-4f
    private val furniture = setOf("header", "footer")

    private class Span(val box: OmniPack.Box, val column: Int, val text: String)

    val OmniPack.Box.region get() = Region(x0, y0, x1, y1)

    private fun content(block: OmniPack.Block): String = block.text.ifBlank {
        block.table?.cells?.sortedWith(compareBy({ it.row }, { it.col }))?.groupBy { it.row }
            ?.values?.joinToString("\n") { row -> row.joinToString(" | ") { it.text } }.orEmpty()
    }.trim()

    private fun body(page: OmniPack.Page) = page.blocks.filter { it.type !in furniture }.sortedBy { it.order }

    private fun spans(block: OmniPack.Block): List<Span> {
        val cells = block.table?.cells.orEmpty()
        return when {
            cells.isNotEmpty() -> cells.sortedWith(compareBy({ it.row }, { it.col }))
                .map { Span(it.box, block.column, it.text) }
            block.lines.isNotEmpty() -> block.lines.map { Span(it.box, it.column, it.text) }
            else -> listOf(Span(block.box, block.column, block.text))
        }
    }

    private fun shared(box: OmniPack.Box, region: Region) =
        maxOf(0f, minOf(box.x1, region.right) - maxOf(box.x0, region.left)) *
            maxOf(0f, minOf(box.y1, region.bottom) - maxOf(box.y0, region.top))

    /** Null means the layout has nothing to say here, and the caller extracts from the PDF instead. */
    fun read(page: OmniPack.Page, region: Region): String? {
        val whole = region == Region(0f, 0f, 1f, 1f)
        val text = if (whole) {
            body(page).map(::content).filter { it.isNotBlank() }.joinToString("\n")
        } else {
            val hits = body(page).flatMap(::spans).filter {
                shared(it.box, region) >= COVERAGE * (it.box.x1 - it.box.x0) * (it.box.y1 - it.box.y0)
            }
            // Main-column affinity: a selection grazing the other column must not mix the two.
            // A negative column marks content that spans the page.
            val main = hits.filter { it.column >= 0 }.groupBy { it.column }
                .maxByOrNull { (_, spans) -> spans.sumOf { shared(it.box, region).toDouble() } }?.key
            hits.filter { it.column < 0 || it.column == main }
                .map { it.text.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        }
        return text.ifBlank { null }
    }

    /** Lines as printed, then whole blocks for text that the lines do not carry. */
    fun places(page: OmniPack.Page): List<List<Pair<String, Region>>> = listOf(
        body(page).flatMap(::spans).map { it.text to it.box.region },
        body(page).map { content(it) to it.box.region },
    )

    fun title(page: OmniPack.Page): String? =
        body(page).firstOrNull { it.type == "title" || it.type == "heading" }?.text?.trim()?.take(48)

    fun outline(layout: OmniPack.Layout): List<Heading> = layout.pages.flatMap { page ->
        body(page).filter { (it.type == "title" || it.type == "heading") && it.text.isNotBlank() }
            .map { Heading(page.index, it.box.region, it.text.trim().take(120), it.type == "title", it.order) }
    }

    /** Position in reading order, comparable with [Heading.order] on the same page. */
    fun order(page: OmniPack.Page, region: Region): Int {
        val blocks = body(page)
        if (region == Region(0f, 0f, 1f, 1f)) return blocks.firstOrNull()?.order ?: 0
        val hit = blocks.maxByOrNull { shared(it.box, region) }?.takeIf { shared(it.box, region) > 0 }
        return hit?.order ?: blocks.lastOrNull { it.box.y0 <= region.top }?.order ?: -1
    }

    fun citation(layout: OmniPack.Layout?, ref: OmniPack.Ref): Citation {
        val block = layout?.pages?.getOrNull(ref.page)?.blocks?.firstOrNull { it.id == ref.blockId }
        return Citation(ref, block?.box?.region, block?.let(::content)?.let { if (it.length > 60) it.take(60) + "…" else it }.orEmpty())
    }
}
