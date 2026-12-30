package dev.lethewind.omniread

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import dev.lethewind.omniread.omnipack.NotesArchive
import dev.lethewind.omniread.omnipack.NotesNotRestored
import dev.lethewind.omniread.omnipack.NotesRefused
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun Context.hostActivity(): ComponentActivity? =
    generateSequence(this) { (it as? ContextWrapper)?.baseContext }
        .filterIsInstance<ComponentActivity>().firstOrNull()

/** The pending Markdown survives a recreation while the system file chooser is in front. */
class Documents(
    private val activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val message: (String) -> Unit,
    // Asks what to do about an earlier archive before exporting; unasked, it is kept.
    private val askRescue: (save: () -> Unit, discard: () -> Unit, keep: () -> Unit) -> Unit =
        { _, _, keep -> keep() },
    imported: (Uri, Boolean) -> Unit,
) : Closeable {
    private val pending get() = File(activity.cacheDir, "pending-excerpt.md")
    private val pendingNotes get() = File(activity.cacheDir, "pending-notes.omninotes.zip")
    private var exporting = false
    // Earlier archives that a failed or interrupted export could not write back.
    private val rescueDirectory get() = File(activity.filesDir, "notes-rescue")
    private fun rescued() = NotesArchive.rescued(rescueDirectory)
    // Which backup the open save-as picker is for; survives a recreation like the other pending files.
    private val rescueChoice get() = File(activity.cacheDir, "pending-rescue")
    private var notesPicked: ((Uri) -> Unit)? = null
    private val registry = activity.activityResultRegistry
    private val file = registry.register("omniread.file", ActivityResultContracts.OpenDocument()) {
        it?.let { uri -> imported(uri, false) }
    }
    private val tree = registry.register("omniread.tree", ActivityResultContracts.OpenDocumentTree()) {
        it?.let { uri -> imported(uri, true) }
    }
    private val create = registry.register("omniread.create", ActivityResultContracts.CreateDocument("text/markdown")) {
        save(it)
    }

    private val createNotes = registry.register("omniread.notes.create",
        ActivityResultContracts.CreateDocument("application/zip")) { saveNotes(it) }
    private val openNotes = registry.register("omniread.notes.open", ActivityResultContracts.OpenDocument()) { uri ->
        val picked = notesPicked
        notesPicked = null
        if (uri != null) picked?.invoke(uri) ?: message("请重新打开书籍后导入批注")
    }

    private val rescueNotes = registry.register("omniread.notes.rescue",
        ActivityResultContracts.CreateDocument("application/zip")) { saveRescued(it) }

    fun exportNotes(name: String, archive: File) {
        val earlier = rescued() ?: return createArchive(name, archive)
        askRescue(
            {
                message("另存后请再次导出")
                offerRescue(earlier)
            },
            {
                earlier.delete()
                createArchive(name, archive)
            },
            { createArchive(name, archive) },
        )
    }

    private fun createArchive(name: String, archive: File) {
        if (!archive.renameTo(pendingNotes)) return message("无法准备导出，请检查剩余空间")
        launchPicker { createNotes.launch(name) }
    }

    fun pickNotes(picked: (Uri) -> Unit) {
        notesPicked = picked
        launchPicker { openNotes.launch(arrayOf("*/*")) }
    }

    private fun offerRescue(backup: File) {
        rescueChoice.writeText(backup.name)
        launchPicker { rescueNotes.launch("recovered" + NotesArchive.SUFFIX) }
    }

    private fun saveRescued(uri: Uri?) {
        if (uri == null) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    // Never substitute another backup: the user was told which original this is.
                    val backup = File(rescueDirectory, rescueChoice.readText())
                    if (!backup.isFile) throw IOException("备份不存在")
                    NotesArchive.deliver(activity.contentResolver, backup, uri, rescueDirectory.apply { mkdirs() })
                    backup.delete()
                }
                message("原批注包已另存")
            } catch (_: Exception) {
                message("另存失败，原内容仍保留在应用内")
            }
        }
    }

    private fun saveNotes(uri: Uri?) {
        // Claimed here, so that a later export cannot replace or delete what this one is sending.
        val archive = File(activity.cacheDir, "sending-notes-${UUID.randomUUID()}.zip")
        pendingNotes.renameTo(archive)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    try {
                        if (uri != null) {
                            val scratch = rescueDirectory.apply { mkdirs() }
                            NotesArchive.deliver(activity.contentResolver, archive, uri, scratch)
                        }
                    } finally {
                        archive.delete()
                    }
                }
                if (uri != null) message("批注包已导出")
            } catch (failure: NotesNotRestored) {
                message("写入失败，原文件可能已损坏。请另选位置保存原批注包")
                offerRescue(failure.backup)
            } catch (refused: NotesRefused) {
                message(refused.message.orEmpty())
            } catch (_: IOException) {
                message("导出失败，请重新选择保存位置")
            } catch (_: SecurityException) {
                message("没有写入权限，请重新选择保存位置")
            }
        }
    }

    fun pick(directory: Boolean) = launchPicker {
        if (directory) tree.launch(null) else file.launch(arrayOf("*/*"))
    }

    fun export(name: String, markdown: String) {
        if (exporting) {
            message("请先完成当前导出")
            return
        }
        exporting = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { pending.writeText(markdown) }
                val opened = launchPicker { create.launch(if (name.endsWith(".md")) name else "$name.md") }
                if (!opened) save(null)
            } catch (_: IOException) {
                exporting = false
                message("无法准备导出，请检查剩余空间")
            }
        }
    }

    private fun launchPicker(launch: () -> Unit): Boolean {
        return try {
            launch()
            true
        } catch (_: ActivityNotFoundException) {
            message("系统文件选择器不可用")
            false
        } catch (_: SecurityException) {
            message("系统限制了文件选择权限")
            false
        }
    }

    private fun save(uri: Uri?) {
        exporting = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val markdown = pending
                    if (uri != null) {
                        val stream = activity.contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
                        stream.use { output -> markdown.inputStream().use { it.copyTo(output) } }
                    }
                    markdown.delete()
                }
                if (uri != null) message("Markdown 已导出")
            } catch (_: IOException) {
                message("导出失败，请重新选择保存位置")
            } catch (_: SecurityException) {
                message("没有写入权限，请重新选择保存位置")
            } finally {
                exporting = false
            }
        }
    }

    override fun close() {
        file.unregister()
        tree.unregister()
        create.unregister()
        createNotes.unregister()
        openNotes.unregister()
        rescueNotes.unregister()
    }
}
