package dev.lethewind.omniread.study

import dev.lethewind.omniread.Note
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Progress
import dev.lethewind.omniread.Region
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
        val text = markdown("测试文档", notes) {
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
        val md = markdown("书", listOf(entry)) { byteArrayOf(-1, -40, -1) }
        assertTrue(md.contains("全页"))
        assertTrue(md.contains("data:image/jpeg;base64,/9j/"))
    }
}
