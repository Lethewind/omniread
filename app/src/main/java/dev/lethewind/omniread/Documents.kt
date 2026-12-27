package dev.lethewind.omniread

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.Closeable
import java.io.File
import java.io.IOException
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
    imported: (Uri, Boolean) -> Unit,
) : Closeable {
    private val pending get() = File(activity.cacheDir, "pending-excerpt.md")
    private var exporting = false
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
    }
}
