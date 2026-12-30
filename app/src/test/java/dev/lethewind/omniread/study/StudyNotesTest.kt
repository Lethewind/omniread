package dev.lethewind.omniread.study

import dev.lethewind.omniread.Note
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Progress
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.omnipack.Heading
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudyNotesTest {
    private fun pin(index: Int) = Pin("id$index", index, Region(0.2f, 0f, 1f, 0.7f), "crop$index.png", index % 2 == 0)

    @Test fun restoreFiltersInvalidPagesAndDuplicatesAndLimitsBothSidesTogether() {
        val state = StudyNotes(Progress(pins = listOf(-1, 0, 0, 7, 1, 2, 3, 4).map(::pin)), pageCount = 6)
        assertEquals((0..3).map(::pin), state.pins)
        assertTrue(state.full)
        assertFalse(state.attach(pin(4)))
        val snapshot = state.pins
        assertTrue(state.dismiss(pin(0)))
        assertFalse(state.dismiss(pin(0)))
        assertFalse(state.attach(pin(1)))
        assertTrue(state.attach(pin(4)))
        assertEquals((0..3).map(::pin), snapshot)
        assertEquals(2, state.pins.count { it.leftSide })
    }

    @Test fun dismissedPinRemainsAnIndependentNoteSourceAfterProgressRoundTrip() {
        val state = StudyNotes(Progress(), 5)
        val pin = pin(2)
        state.attach(pin)
        state.record(pin, "  有趣的图  ")
        state.dismiss(pin)
        val encoded = Json.encodeToString(Progress(pins = state.pins, notes = state.notes))
        val restored = StudyNotes(Json.decodeFromString<Progress>(encoded), 5)
        assertTrue(restored.pins.isEmpty())
        assertEquals(Note(2, "有趣的图", pin), restored.notes.single())
        assertEquals(pin, restored.sourceFor(SourcePage(2, pin.region)))
    }

    @Test fun portableMarkdownIncludesSourceCoordinatesAndExactEmbeddedBytes() = runBlocking {
        val pin = pin(2)
        val bytes = ByteArray(300) { it.toByte() }
        val notes = listOf(Note(2, "第一行\n第二行", pin), Note(0, "旧版文本笔记"))
        val text = markdown("测试文档", notes.map { NoteEntry(it) }) {
            assertEquals(pin, it)
            bytes
        }
        assertTrue(text.contains("来源：《测试文档》 · 第 3 页"))
        assertTrue(text.contains("0.2, 0.0 → 1.0, 0.7"))
        assertTrue(text.contains("> 第一行\n> 第二行"))
        assertTrue(text.contains("第 1 页") && text.contains("旧版文本笔记"))
        assertFalse(text.contains(pin.image))
        val encoded = text.substringAfter("data:image/png;base64,").substringBefore(')')
        assertArrayEquals(bytes, Base64.getDecoder().decode(encoded))
    }

    @Test fun wholePageAndOlderJpegHaveCorrectLabelAndMediaType() = runBlocking {
        val entry = Note(0, "概览", pin(0).copy(region = wholePage, image = "old.jpg"))
        val md = markdown("书", listOf(NoteEntry(entry))) { byteArrayOf(-1, -40, -1) }
        assertTrue(md.contains("全页"))
        assertTrue(md.contains("data:image/jpeg;base64,/9j/"))
    }

    @Test fun textExportGroupsByPageAndLeavesPicturesOut() = runBlocking {
        val picture = ByteArray(400_000) { it.toByte() }
        val whole = pin(0).copy(region = wholePage)
        val entries = listOf(
            Note(2, "第一行\n\n第二行", pin(2)), Note(0, "旧版文本笔记"), Note(2, IMAGE_EXCERPT, pin(2)), Note(0, "概览", whole),
        ).map { NoteEntry(it) }
        val light = markdown("测试<文档>", entries)
        val full = markdown("测试<文档>", entries) { picture }
        assertEquals("""
            # 测试&lt;文档&gt; · 研读笔记

            - 来源：《测试&lt;文档&gt;》
            - 批注：4 条

            ## 第 1 页 [P.1]

            ### 批注 1

            来源：《测试&lt;文档&gt;》 · 第 1 页

            **批注**

            > 旧版文本笔记

            ### 批注 2

            来源：《测试&lt;文档&gt;》 · 第 1 页 · 全页（原页左上至右下：0.0, 0.0 → 1.0, 1.0）

            **批注**

            > 概览

            ## 第 3 页 [P.3]

            ### 批注 3

            来源：《测试&lt;文档&gt;》 · 第 3 页 · 框选（原页左上至右下：0.2, 0.0 → 1.0, 0.7）

            **批注**

            > 第一行
            >
            > 第二行

            ### 批注 4

            来源：《测试&lt;文档&gt;》 · 第 3 页 · 框选（原页左上至右下：0.2, 0.0 → 1.0, 0.7）

            **摘录**

            > 图像摘录，图片见原页或完整导出
        """.trimIndent() + "\n", light)
        assertFalse(light.contains("base64") || light.contains("![") || light.contains("crop2.png"))
        assertEquals(3, Regex("data:image/png;base64,").findAll(full).count())
        assertTrue(light.encodeToByteArray().size < 2048)
    }

    @Test fun chaptersFollowReadingOrderAndQuotesStayApartFromComments() = runBlocking {
        fun at(page: Int, top: Float) = Pin("p$page$top", page, Region(.1f, top, .4f, top + .1f), "x.png", false)
        val chapters = listOf(
            Heading(0, wholePage, "论文标题", true, 0), Heading(1, wholePage, "方法", false, 5), Heading(0, wholePage, "引言", false, 3),
        )
        val text = markdown("书", listOf(
            // Lower on the page but earlier in reading order: the left column comes first.
            NoteEntry(Note(1, "右栏", at(1, .1f)), "右栏原文", 7),
            NoteEntry(Note(1, "左栏", at(1, .8f)), "左栏原文", 4),
            NoteEntry(Note(0, "摘要", at(0, .2f)), "摘 要", 1),
            NoteEntry(Note(3, "", null)),
        ), chapters, "ab12")
        val expected = listOf("SHA-256：`ab12`", "## 章节之前", "### 第 1 页", "> 摘 要", "## 引言", "### 第 2 页",
            "**引文**", "> 左栏原文", "**批注**", "> 左栏\n", "## 方法", "### 第 2 页", "> 右栏原文", "> 右栏\n", "### 第 4 页", "（无文字）")
        var from = 0
        for (part in expected) {
            val found = text.indexOf(part, from)
            assertTrue("$part\n$text", found >= 0)
            from = found + part.length
        }
        assertFalse(text.contains("## 论文标题"))
        assertFalse("an excerpt is not repeated as a comment", text.contains("> 摘要"))
    }

    @Test fun aWholePageIsQuotedOnlyWhenTheNoteIsThatPage() {
        assertEquals("全 文", noteEntry(Note(0, "全文"), "全 文", 0).excerpt)
        assertEquals("", noteEntry(Note(0, "想法"), "全文", 0).excerpt)
        assertEquals("选区", noteEntry(Note(0, "想法", pin(0)), "选区", 0).excerpt)
    }
}
