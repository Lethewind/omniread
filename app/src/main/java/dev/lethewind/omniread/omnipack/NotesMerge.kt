package dev.lethewind.omniread.omnipack

import dev.lethewind.omniread.Note
import dev.lethewind.omniread.NoteOrigin
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.study.IMAGE_EXCERPT
import dev.lethewind.omniread.study.wholePage
import kotlin.math.roundToInt

internal val Note.region get() = pin?.region ?: wholePage

/** Stable across exports: the id a note arrived with, or one derived from its place and text. */
internal val Note.archiveId get() = origin?.id ?: contentId

internal val Note.contentId
    get() = NotesArchive.sha256("$page|$region|$text".toByteArray()).take(32)

/** The reader keeps one text per note. */
internal val ArchivedNote.body get() = comment.ifBlank { excerpt }.ifBlank { IMAGE_EXCERPT }

/**
 * What an import changes. [index] is the position of an existing note, or null for a new one.
 * If [picture] is set, [note] still needs its pin made from it.
 */
internal data class NoteChange(val index: Int?, val note: Note, val picture: ArchivedNote?)

internal data class NotesMerge(val changes: List<NoteChange>, val added: Int, val merged: Int, val skipped: Int) {
    val message get() = when {
        added + merged + skipped == 0 -> "批注包中没有批注"
        added + merged == 0 -> "这些批注已经在本书中，跳过 $skipped 条"
        else -> "批注导入完成：新增 $added 条，合并 $merged 条，跳过 $skipped 条"
    }

    private data class Anchor(val page: Int, val left: Int, val top: Int, val right: Int, val bottom: Int)

    private class Slot(val index: Int?, val order: Int, var note: Note) {
        var picture: ArchivedNote? = null
        var touched = false
        var improved = false
        val at get() = note.origin?.at ?: 0
        val blank get() = note.text.isBlank() || note.text == IMAGE_EXCERPT
    }

    companion object {
        // Other writers may round coordinates differently.
        private fun anchor(page: Int, region: Region): Anchor {
            fun grid(value: Float) = (value * 1000).roundToInt()
            return Anchor(page, grid(region.left), grid(region.top), grid(region.right), grid(region.bottom))
        }

        private fun plain(text: String) = text.lines().joinToString("\n") { it.trimEnd() }.trim()

        /**
         * The same place and text is the same note. The same id with a later export time replaces the
         * text. An excerpt without words is filled in by one with words. Everything else is added, so
         * no text is lost, and a second import of the same archive changes nothing.
         */
        fun plan(local: List<Note>, incoming: List<ArchivedNote>, exportedAt: Long): NotesMerge {
            val slots = ArrayList<Slot>()
            val byText = HashMap<Pair<Anchor, String>, Slot>()
            val byId = HashMap<String, Slot>()
            val byPlace = HashMap<Anchor, MutableList<Slot>>()
            fun register(slot: Slot) {
                val note = slot.note
                // A slot moved here from another place must not answer for the old one.
                val place = anchor(note.page, slot.picture?.region ?: note.region)
                byText.putIfAbsent(place to plain(note.text), slot)
                byId.putIfAbsent(note.archiveId, slot)
                byPlace.getOrPut(place) { mutableListOf() }.let { if (slot !in it) it += slot }
            }
            fun forget(slot: Slot) {
                val place = anchor(slot.note.page, slot.picture?.region ?: slot.note.region)
                byText.remove(place to plain(slot.note.text), slot)
                byPlace[place]?.remove(slot)
            }
            local.forEachIndexed { index, note -> Slot(index, index, note).also { slots += it }.let(::register) }

            fun rewrite(slot: Slot, item: ArchivedNote, moved: Boolean) {
                forget(slot)
                slot.note = slot.note.copy(page = item.page, text = item.body,
                    pin = if (moved) null else slot.note.pin, origin = NoteOrigin(item.id, exportedAt))
                if (moved || slot.note.pin == null && slot.picture == null && item.crop != null) slot.picture = item
                slot.touched = true
                slot.improved = true
                register(slot)
            }

            fun isBlank(item: ArchivedNote) = item.body == IMAGE_EXCERPT
            // Notes with words first, so that the order inside the archive does not matter.
            for ((order, item) in incoming.withIndex().sortedBy { isBlank(it.value) }) {
                val place = anchor(item.page, item.region)
                val same = byText[place to plain(item.body)]
                val known = byId[item.id]
                val here = byPlace[place].orEmpty()
                val empty = here.firstOrNull { it.blank }
                when {
                    same != null -> {
                        if (same.note.pin == null && same.picture?.crop == null && item.crop != null) {
                            same.picture = item
                            same.touched = true
                            same.improved = true
                        }
                        // Remember the later export, or an older archive could bring back older words.
                        if (same === known && same.at < exportedAt) {
                            same.note = same.note.copy(origin = NoteOrigin(item.id, exportedAt))
                            same.touched = true
                        }
                    }
                    isBlank(item) && (known != null || here.isNotEmpty()) -> Unit
                    known != null && known.at > exportedAt -> Unit
                    known != null && known.at < exportedAt ->
                        rewrite(known, item, moved = anchor(known.note.page, known.picture?.region ?: known.note.region) != place)
                    empty != null -> rewrite(empty, item, moved = false)
                    else -> Slot(null, order, Note(item.page, item.body, origin = NoteOrigin(item.id, exportedAt))).also {
                        it.picture = item
                        it.touched = true
                        slots += it
                        register(it)
                    }
                }
            }
            val changed = slots.filter { it.touched }.sortedWith(compareBy({ it.index == null }, { it.order }))
            val added = changed.count { it.index == null }
            val merged = changed.count { it.index != null && it.improved }
            return NotesMerge(changed.map { NoteChange(it.index, it.note, it.picture) },
                added, merged, incoming.size - added - merged)
        }
    }
}
