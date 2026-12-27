package dev.lethewind.omniread.study

import dev.lethewind.omniread.Note
import dev.lethewind.omniread.Region
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionTest {
    private val pages = parseSample(
        """[
            {"title":"第一章","text":"背景。简介。样本来自湖泊。珊瑚覆盖率上升。","extra":1},
            {"title":"第二章","text":"湖泊的水位升高。"},
            {"title":"第三章","text":"珊瑚覆盖率的计算公式见图。"},
            {"title":"Methods","text":"Baseline performance increased."}
        ]"""
    )

    @Test fun sectionsRetainLateEvidenceAndNeverMixOtherPagesIntoACrop() = runBlocking {
        val pages = listOf(PageText(text = "限定范围"), PageText(text = "无关内容。".repeat(700) + "光谱观测结果。"))
        val result = readingContext(SourcePage(0), pages.first(), setOf("光谱"), pages.size) { pages[it] }
        assertTrue(result.any { it.page == 1 && it.part > 1 && it.text.contains("光谱") })
        assertTrue(result.all { it.text.length <= 1200 })
        val crop = SourcePage(0, Region(.2f, .2f, .8f, .8f))
        val restricted = readingContext(crop, pages.first(), setOf("光谱"), pages.size) { error("越出选区") }
        assertEquals(listOf("限定范围"), restricted.map { it.text })
        val reply = citedReply("回答 [p. 2] [P.2] [P.4] [P.0] [P.123456789012]", 0, setOf(0, 1))
        assertEquals("回答 [P.2] [P.2]", reply.text)
        assertEquals(listOf(1), reply.pages)
        assertEquals(listOf(0), citedReply("摘要", 0, setOf(0)).pages)
    }

    @Test fun summarySkipsRunningHeaderAndJoinsPrintedLines() = runBlocking {
        val article = PageText("Abstract", "Paper title\nPage 1\nAuthors\nAbstract. An experiment with\nseveral examples.")
        val answer = localAnswer(SourcePage(0), "概括", article, "", emptyList(), 1) { article }
        assertTrue(answer.contains("An experiment with several examples."))
        assertFalse(answer.contains("Authors"))
    }

    @Test fun chineseQuestionRanksRelevantSentencesAndCitesMatchingPage() = runBlocking {
        val answer = localAnswer(SourcePage(0), "请问珊瑚覆盖率是什么？", pages.first(), "", emptyList(), pages.size) {
            pages[it]
        }
        assertTrue(answer.contains("第一章"))
        assertTrue(answer.contains("珊瑚覆盖率上升。"))
        assertTrue(answer.contains("第 3 页 · 第三章 · 珊瑚覆盖率的计算公式见图。"))
        assertFalse(answer.contains("水位升高"))
    }

    @Test fun latinQuestionIsCaseInsensitiveAndUsesRelevantNotes() = runBlocking {
        val answer = localAnswer(SourcePage(1), "BASELINE", pages[1], "", listOf(Note(0, "baseline 需要复核")), pages.size) {
            pages[it]
        }
        assertTrue(answer.contains("笔记 · 第 1 页 · baseline 需要复核"))
        assertTrue(answer.contains("第 4 页 · Methods · Baseline performance increased."))
    }

    @Test fun unindexedCropSeparatesImageFromContainingPageAndSummarySkipsOtherPages() = runBlocking {
        val source = SourcePage(1, Region(0.2f, 0.3f, 0.9f, 0.8f))
        val answer = localAnswer(source, "简要概括内容", PageText(), "图像摘要", emptyList(), pages.size) {
            check(it == source.page)
            pages[it]
        }
        assertTrue(answer.contains("第 2 页 · (20%, 30%)"))
        assertTrue(answer.contains("图像摘要"))
        assertTrue(answer.contains("所在页参考 · 湖泊的水位升高。"))
    }

    @Test fun noPlatformTextAndNoSampleStillUseImageAndPageNotes() = runBlocking {
        assertTrue(parseSample("not-json").isEmpty())
        val answer = localAnswer(SourcePage(0), "概括", PageText(), "图像信息", listOf(Note(0, "已知线索")), 0) {
            error("不应访问索引")
        }
        assertTrue(answer.contains("图像信息"))
        assertTrue(answer.contains("已知线索"))
    }
}
