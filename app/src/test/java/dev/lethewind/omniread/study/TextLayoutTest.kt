package dev.lethewind.omniread.study

import dev.lethewind.omniread.Region
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The page follows the bundled paper: Letter, 0.7 inch margins and a 0.32 inch gutter. */
class TextLayoutTest {
    private val page = PageSize(612, 792)
    private val leftColumn = 50f..294f
    private val rightColumn = 318f..562f

    private fun line(text: String, left: Float, top: Float, right: Float, height: Float = 10f) =
        TextLine(PageBox(left, top, right, top + height), text)

    private fun column(name: String, span: ClosedFloatingPointRange<Float>, count: Int = 40, top: Float = 100f) =
        List(count) { index ->
            // Every fifth line ends a paragraph with one short word.
            val right = if (index % 5 == 4) span.start + 18 else span.endInclusive
            line("$name$index", span.start, top + index * 14, right)
        }

    private val header = listOf(line("Running title", 50f, 26f, 200f), line("Page 3", 530f, 26f, 562f))
    private val footer = listOf(line("- 3 -", 296f, 760f, 316f))
    private val paper = header + column("L", leftColumn) + column("R", rightColumn) + footer

    private fun region(left: Float, top: Float, right: Float, bottom: Float) =
        Region(left / page.width, top / page.height, right / page.width, bottom / page.height)

    private fun select(
        lines: List<TextLine>, left: Float, top: Float, right: Float, bottom: Float, rules: SelectionRules = SelectionRules(),
    ) = TextLayout(page, lines, rules).select(region(left, top, right, bottom))
        .map { row -> row.joinToString(" ") { it.text!! } }

    private fun names(prefix: String, range: IntRange) = range.map { "$prefix$it" }

    @Test fun findsTheGutterOnlyBetweenRealColumns() {
        assertEquals(306f, TextLayout(page, paper).gutter!!, 3f)
        assertNull(TextLayout(page, column("S", 50f..562f)).gutter)
        assertNull(TextLayout(page, emptyList()).gutter)
        // Aligned table cells inside a page of full-width prose.
        val cells = (0 until 6).flatMap { listOf(line("a", 100f, 700f + it * 12, 150f), line("b", 400f, 700f + it * 12, 450f)) }
        assertNull(TextLayout(page, column("S", 50f..562f, 30) + cells).gutter)
        // One overfull line reaches into the gap.
        val overfull = paper + line("overfull", 50f, 672f, 312f)
        assertNotNull(TextLayout(page, overfull).gutter)
    }

    @Test fun slippingByTwoPointsOnAnySideKeepsEveryLine() {
        // Lines 2 to 6 occupy y 128..194 and x 50..294.
        for (dx in listOf(-2f, -1f, 0f, 1f, 2f)) for (dy in listOf(-2f, -1f, 0f, 1f, 2f)) {
            assertEquals("moved $dx, $dy", names("L", 2..6), select(paper, 50 + dx, 128 + dy, 294 + dx, 194 + dy))
        }
        assertEquals(names("L", 2..6), select(paper, 52f, 130f, 292f, 192f))
        assertEquals(names("L", 2..6), select(paper, 48f, 126f, 296f, 196f))
    }

    @Test fun coverageThresholdIsExactAndConfigurable() {
        val lines = listOf(line("target", 100f, 300f, 200f, 20f))
        assertEquals(listOf("target"), select(lines, 90f, 290f, 210f, 313f))
        assertTrue(select(lines, 90f, 290f, 210f, 312f).isEmpty())
        assertEquals(listOf("target"), select(lines, 90f, 290f, 165f, 330f))
        assertTrue(select(lines, 90f, 290f, 164f, 330f).isEmpty())
        assertEquals(listOf("target"), select(lines, 90f, 290f, 210f, 311f, SelectionRules(minCoverage = .5f)))
        assertTrue(select(lines, 90f, 290f, 210f, 313f, SelectionRules(minCoverage = .9f)).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { SelectionRules(minCoverage = 0f) }
    }

    @Test fun thinFootnoteSurvivesASlipThatCostsHalfItsHeight() {
        val lines = listOf(line("note", 100f, 300f, 300f, 4.5f))
        assertEquals(listOf("note"), select(lines, 90f, 302f, 310f, 330f))
        assertTrue(select(lines, 90f, 302f, 310f, 330f, SelectionRules(edgeSlack = 0f)).isEmpty())
        assertTrue(select(lines, 90f, 303f, 310f, 330f).isEmpty())
    }

    @Test fun neitherColumnLeaksIntoTheOther() {
        // Reaches 24 points into the other column, enough to swallow its short last lines whole.
        assertEquals(names("L", 0..39), select(paper, 45f, 95f, 342f, 670f))
        // The same slip from the right covers the ends of the left column.
        assertEquals(names("R", 0..39), select(paper, 270f, 95f, 570f, 670f))
        val leftover = column("L", leftColumn) + column("R", rightColumn).map {
            if (it.text == "R4") it.copy(box = PageBox(318f, it.box.top, 330f, it.box.bottom)) else it
        }
        assertEquals(names("L", 0..39), select(leftover, 45f, 95f, 332f, 670f))
    }

    @Test fun aNarrowFrameStaysInTheColumnItMostlyCovers() {
        val formula = column("L", leftColumn, 10) + column("R", rightColumn) +
            line("E = mc2", 120f, 400f, 220f) + line("(4)", 280f, 400f, 294f)
        assertEquals(listOf("E = mc2 (4)"), select(formula, 110f, 390f, 340f, 420f))
        assertEquals(listOf("E = mc2"), select(formula, 110f, 390f, 230f, 420f))
    }

    @Test fun bothColumnsAreReadOneAfterTheOtherAroundAWideTitle() {
        val title = line("Wide title", 80f, 300f, 530f, 12f)
        val lines = column("A", leftColumn, 6) + column("B", rightColumn, 6) + title +
            column("C", leftColumn, 6, 340f) + column("D", rightColumn, 6, 340f)
        val expected = names("A", 0..5) + names("B", 0..5) + "Wide title" + names("C", 0..5) + names("D", 0..5)
        assertEquals(expected, select(lines.shuffled(java.util.Random(7)), 40f, 90f, 572f, 500f))
        // The title belongs to neither column alone.
        assertEquals(names("A", 0..5) + names("C", 0..5), select(lines, 45f, 90f, 300f, 500f))
    }

    @Test fun headersFootersAndPageNumbersStayOutUnlessTheyAreAllThatWasFramed() {
        assertEquals(names("L", 0..39) + names("R", 0..39), select(paper, 0f, 0f, 612f, 792f))
        assertEquals(listOf("Running title Page 3"), select(paper, 40f, 20f, 572f, 40f))
        assertEquals(listOf("- 3 -"), select(paper, 280f, 750f, 330f, 780f))
        // A number that sits close to the text is still a number, a word there is still text.
        val tight = column("S", 50f..562f, 43, 130f)
        assertEquals(names("S", 0..42), select(tight + line("17", 300f, 733f, 312f), 0f, 0f, 612f, 792f))
        assertEquals(names("S", 0..42) + "end.", select(tight + line("end.", 50f, 733f, 80f), 0f, 0f, 612f, 792f))
    }

    @Test fun textThatStartsHighOnThePageIsNotMistakenForAHeader() {
        val dense = column("L", leftColumn, 50, 40f) + column("R", rightColumn, 50, 40f)
        assertEquals(names("L", 0..49) + names("R", 0..49), select(dense, 0f, 0f, 612f, 792f))
        val titled = column("S", 50f..562f, 40) + line("Big title", 60f, 30f, 500f, 22f)
        assertEquals("Big title", select(titled, 0f, 0f, 612f, 792f).first())
    }
}
