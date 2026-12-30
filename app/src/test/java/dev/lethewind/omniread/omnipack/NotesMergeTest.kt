package dev.lethewind.omniread.omnipack

import dev.lethewind.omniread.Note
import dev.lethewind.omniread.NoteOrigin
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.study.IMAGE_EXCERPT
import dev.lethewind.omniread.study.wholePage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotesMergeTest {
    private val box = Region(.1f, .2f, .3f, .4f)
    private fun pin(page: Int = 0, region: Region = box) = Pin("pin$page", page, region, "own.png", true)
    private fun item(id: String, text: String, page: Int = 0, region: Region = box, crop: File? = null, excerpt: String = "") =
        ArchivedNote(id, page, "page", 0, region, excerpt, text, crop)

    private fun NotesMerge.counts() = Triple(added, merged, skipped)

    /** What the reader does with a plan, with a stand-in for saved pictures. */
    private fun List<Note>.import(at: Long, vararg items: ArchivedNote): Pair<List<Note>, NotesMerge> {
        val plan = NotesMerge.plan(this, items.toList(), at)
        val ready = plan.changes.map { change ->
            change.index to (change.picture?.takeIf { it.crop != null || it.region != wholePage }
                ?.let { change.note.copy(pin = Pin("new", it.page, it.region, "new.png", false)) } ?: change.note)
        }
        val changed = ready.filter { it.first != null }.associate { it.first!! to it.second }
        return mapIndexed { i, note -> changed[i] ?: note } + ready.filter { it.first == null }.map { it.second } to plan
    }

    @Test fun repeatedImportAddsNothingAndCopiesCollapse() {
        val items = arrayOf(item("a", "想法"), item("b", "想法"), item("c", "整页", 2, wholePage))
        val (once, first) = emptyList<Note>().import(5, *items)
        assertEquals(Triple(2, 0, 1), first.counts())
        val (twice, second) = once.import(5, *items)
        assertEquals(once, twice)
        assertEquals(Triple(0, 0, 3), second.counts())
        assertTrue(second.message.startsWith("这些批注已经在本书中"))
        assertEquals("批注包中没有批注", once.import(5).second.message)
    }

    @Test fun roundingAndLineEndingsDoNotMakeANewNote() {
        val local = listOf(Note(0, "一\n二", pin()))
        val near = Region(.10001f, .2f, .3f, .40002f)
        assertEquals(Triple(0, 0, 1), local.import(5, item("x", "一 \r\n二\n", region = near)).second.counts())
    }

    @Test fun laterEditsReplaceAndOlderArchivesNeverBringTextBack() {
        val local = listOf(Note(0, "初稿", pin()))
        val id = local.single().archiveId
        val (edited, plan) = local.import(20, item(id, "定稿"))
        assertEquals(Triple(0, 1, 0), plan.counts())
        assertEquals(Note(0, "定稿", pin(), NoteOrigin(id, 20)), edited.single())
        assertEquals(id, edited.single().archiveId)
        for (text in listOf("初稿", "旧改")) assertEquals(edited, edited.import(10, item(id, text)).first)
        // Seeing the same words in a later export also dates them.
        val (dated, silent) = edited.import(30, item(id, "定稿"))
        assertEquals(Triple(0, 0, 1), silent.counts())
        assertEquals(dated, dated.import(25, item(id, "中间稿")).first)
    }

    @Test fun undatedConflictsKeepBothTexts() {
        val local = listOf(Note(0, "甲", pin()))
        val (both, plan) = local.import(0, item(local.single().archiveId, "乙"))
        assertEquals(Triple(1, 0, 0), plan.counts())
        assertEquals(listOf("甲", "乙"), both.map { it.text })
        assertEquals(both, both.import(0, item(local.single().archiveId, "乙")).first)
    }

    @Test fun wordsFillAnEmptyExcerptAndEmptyOnesNeverEraseWords() {
        val local = listOf(Note(0, IMAGE_EXCERPT, pin()))
        val (filled, plan) = local.import(5, item("x", "有内容"))
        assertEquals(Triple(0, 1, 0), plan.counts())
        assertEquals("有内容", filled.single().text)
        assertEquals("own.png", filled.single().pin!!.image)
        assertEquals(filled, filled.import(9, item("x", ""), item("y", "  ")).first)
    }

    @Test fun orderInsideTheArchiveDoesNotMatterForEmptyNotes() {
        val words = item("w", "文字")
        val empty = item("e", "")
        for (items in listOf(arrayOf(words, empty), arrayOf(empty, words))) {
            val (notes, plan) = emptyList<Note>().import(5, *items)
            assertEquals(listOf("文字"), notes.map { it.text })
            assertEquals(Triple(1, 0, 1), plan.counts())
        }
    }

    @Test fun newNotesKeepArchiveOrderAndFallBackToTheExcerpt() {
        val (notes, _) = emptyList<Note>().import(5,
            item("3", "", 9), item("1", "后页", 7), item("2", "", 1, excerpt = "原文"))
        assertEquals(listOf(9 to IMAGE_EXCERPT, 7 to "后页", 1 to "原文"), notes.map { it.page to it.text })
    }

    @Test fun aPictureIsAddedOnlyWhereNoneExists() {
        val local = listOf(Note(1, "整页"))
        val picture = item("p", "整页", 1, wholePage, File("crop.png"))
        val (notes, plan) = local.import(5, picture)
        assertEquals(Triple(0, 1, 0), plan.counts())
        assertNotNull(notes.single().pin)
        assertEquals(notes, notes.import(5, picture).first)
        assertNull(local.import(5, item("p", "整页", 1, wholePage)).first.single().pin)
    }

    @Test fun aNoteMovedElsewhereTakesItsNewPlaceAndFreesTheOld() {
        val local = listOf(Note(0, "甲", pin()))
        val id = local.single().archiveId
        val (moved, plan) = local.import(5, item(id, "甲改", 3), item("other", "甲"))
        assertEquals(Triple(1, 1, 0), plan.counts())
        assertEquals(listOf(3 to "甲改", 0 to "甲"), moved.map { it.page to it.text })
        assertEquals(3, moved.first().pin!!.page)
        assertEquals(moved, moved.import(5, item(id, "甲改", 3), item("other", "甲")).first)
    }

    @Test fun existingNotesAreNeverRemovedEvenIfEqual() {
        val local = listOf(Note(0, "同"), Note(0, "同"))
        assertEquals(local, local.import(5, item("z", "同", region = wholePage)).first)
    }
}
