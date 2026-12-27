package dev.lethewind.omniread.contracts

import dev.lethewind.omniread.Note
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Progress
import dev.lethewind.omniread.Region
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Persistence contract for [Progress], [Pin] and [Note].
 * The reader stores snapshots as JSON, so field names, defaults and
 * round-trip equality must stay stable across versions.
 */
class ProgressJsonContractTest {

    /** Lenient reader used for snapshots written by older or newer builds. */
    private val json = Json { ignoreUnknownKeys = true }

    /** Writer that always emits every field, used to lock the wire names. */
    private val fullJson = Json { encodeDefaults = true }

    private val region = Region(0.1f, 0.2f, 0.9f, 0.8f)
    private val pin = Pin(
        id = "pin-1",
        page = 3,
        region = region,
        image = "pins/pin-1.png",
        leftSide = true,
    )
    private val note = Note(page = 3, text = "第一行\n第二行", pin = pin)

    @Test
    fun defaultProgressUsesZeroPageAndEmptyCollections() {
        val progress = Progress()
        assertEquals(0, progress.page)
        assertEquals(0, progress.total)
        assertEquals(0L, progress.updated)
        assertTrue(progress.bookmarks.isEmpty())
        assertTrue(progress.pins.isEmpty())
        assertTrue(progress.notes.isEmpty())

        // kotlinx.serialization omits default-valued properties unless asked.
        assertEquals("{}", json.encodeToString(Progress.serializer(), progress))

        // Field names are part of the persisted contract.
        assertEquals(
            """{"page":0,"total":0,"updated":0,"bookmarks":[],"pins":[],"notes":[],"captions":[],"comic":null}""",
            fullJson.encodeToString(Progress.serializer(), progress),
        )
    }

    @Test
    fun progressPinsAndNotesSurviveJsonRoundTrip() {
        val progress = Progress(
            page = 4,
            total = 12,
            updated = 1_700_000_000_000L,
            bookmarks = setOf(0, 4, 9),
            pins = listOf(pin),
            notes = listOf(note),
        )

        val encoded = json.encodeToString(Progress.serializer(), progress)
        val restored = json.decodeFromString(Progress.serializer(), encoded)

        assertEquals(progress, restored)
        assertEquals(setOf(0, 4, 9), restored.bookmarks)
        assertEquals(listOf(pin), restored.pins)
        assertEquals(listOf(note), restored.notes)
        assertEquals("pins/pin-1.png", restored.pins.single().image)
        assertTrue(restored.pins.single().leftSide)
        assertEquals(region, restored.pins.single().region)
        assertEquals("第一行\n第二行", restored.notes.single().text)
        assertEquals(pin, restored.notes.single().pin)
    }

    @Test
    fun pinWireShapeKeepsEveryField() {
        val encoded = fullJson.encodeToString(Pin.serializer(), pin)
        assertEquals(
            """{"id":"pin-1","page":3,"region":{"left":0.1,"top":0.2,"right":0.9,"bottom":0.8},""" +
                """"image":"pins/pin-1.png","leftSide":true}""",
            encoded,
        )
        assertEquals(pin, json.decodeFromString(Pin.serializer(), encoded))
    }

    @Test
    fun noteWithoutPinRoundTripsAsNullAndKeepsFieldName() {
        val plain = Note(page = 7, text = "纯文本笔记")
        val encoded = fullJson.encodeToString(Note.serializer(), plain)
        assertTrue("encoded=$encoded", encoded.contains("\"pin\":null"))
        assertEquals(plain, json.decodeFromString(Note.serializer(), encoded))
    }

    @Test
    fun oldDataMissingNewFieldsDecodesWithDefaults() {
        // 旧版本快照：只有 page/total/bookmarks，没有 updated/pins/notes。
        val legacy = """{"page":2,"total":8,"bookmarks":[1,5]}"""
        val restored = json.decodeFromString(Progress.serializer(), legacy)
        assertEquals(2, restored.page)
        assertEquals(8, restored.total)
        assertEquals(0L, restored.updated)
        assertEquals(setOf(1, 5), restored.bookmarks)
        assertTrue(restored.pins.isEmpty())
        assertTrue(restored.notes.isEmpty())
    }

    @Test
    fun oldDataWithoutOptionalNotePinDecodesAsNull() {
        val legacy = """{"page":1,"text":"旧版笔记"}"""
        val restored = json.decodeFromString(Note.serializer(), legacy)
        assertEquals(1, restored.page)
        assertEquals("旧版笔记", restored.text)
        assertEquals(null, restored.pin)
    }

    @Test
    fun unknownKeysAreIgnoredWhenReadingNewerSnapshots() {
        val newer = """
            {"page":1,"total":2,"updated":3,"bookmarks":[],
             "pins":[],"notes":[],"futureField":42,"futureNested":{"a":1}}
        """.trimIndent()
        val restored = json.decodeFromString(Progress.serializer(), newer)
        assertEquals(1, restored.page)
        assertFalse(restored.pins.isNotEmpty())
    }
}
