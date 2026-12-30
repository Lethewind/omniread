package dev.lethewind.omniread

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.time.Duration
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class DocumentsTest {
    private fun settle(done: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            if (done()) return
            Thread.sleep(10)
        } while (System.nanoTime() < end)
        error("File chooser did not finish")
    }

    @Test fun importsRouteTreeAndSingleFileAndRespectCancellation() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val scope = MainScope()
            val selected = mutableListOf<Pair<Uri, Boolean>>()
            val uri = Uri.parse("content://example.org/book")
            Documents(activity, scope, { error(it) }) { data, tree -> selected += data to tree }.use { documents ->
                listOf(false, true, false).forEachIndexed { index, tree ->
                    documents.pick(tree)
                    val target = shadowOf(activity).nextStartedActivityForResult.intent
                    assertEquals(if (tree) Intent.ACTION_OPEN_DOCUMENT_TREE else Intent.ACTION_OPEN_DOCUMENT, target.action)
                    val result = if (index == 2) Activity.RESULT_CANCELED else Activity.RESULT_OK
                    shadowOf(activity).receiveResult(target, result, Intent().setData(uri))
                }
                assertEquals(listOf(uri to false, uri to true), selected)
            }
            scope.cancel()
        }
    }

    private fun started(activity: ComponentActivity): Intent {
        var launch: Intent? = null
        settle {
            launch = shadowOf(activity).nextStartedActivityForResult?.intent
            launch != null
        }
        return requireNotNull(launch)
    }

    private fun choose(activity: ComponentActivity, intent: Intent, uri: Uri) =
        shadowOf(activity).receiveResult(intent, Activity.RESULT_OK, Intent().setData(uri))

    private fun archive(activity: ComponentActivity, text: String) =
        File(activity.cacheDir, "export.zip").apply { writeText(text) }

    @Test fun aSecondExportLeavesTheBackupOfARunningDeliveryAlone() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val scope = MainScope()
            val first = Uri.parse("content://example.org/first")
            val second = Uri.parse("content://example.org/second")
            var content = "earlier".toByteArray()
            var writes = 0
            val writing = CountDownLatch(1)
            val release = CountDownLatch(1)
            shadowOf(activity.contentResolver).registerInputStreamSupplier(first) { content.inputStream() }
            shadowOf(activity.contentResolver).registerOutputStreamSupplier(first) {
                val attempt = writes++
                content = ByteArray(0)
                object : OutputStream() {
                    override fun write(byte: Int) { content += byte.toByte() }
                    override fun write(data: ByteArray, offset: Int, count: Int) {
                        if (attempt == 0) {
                            writing.countDown()
                            release.await(10, TimeUnit.SECONDS)
                            throw IOException("full")
                        }
                        content += data.copyOfRange(offset, offset + count)
                    }
                }
            }
            val other = ByteArrayOutputStream()
            shadowOf(activity.contentResolver).registerInputStream(second, ByteArray(0).inputStream())
            shadowOf(activity.contentResolver).registerOutputStream(second, other)
            val notices = mutableListOf<String>()
            Documents(activity, scope, { notices += it }) { _, _ -> error("Unexpected import") }.use { documents ->
                documents.exportNotes("a.zip", archive(activity, "one"))
                choose(activity, started(activity), first)
                settle { writing.count == 0L }
                documents.exportNotes("b.zip", archive(activity, "two"))
                choose(activity, started(activity), second)
                settle { notices.isNotEmpty() }
                assertEquals(listOf("批注包已导出"), notices)
                assertEquals("two", other.toString("UTF-8"))
                release.countDown()
                settle { notices.size == 2 }
                assertEquals("earlier", String(content))
            }
            scope.cancel()
        }
    }

    @Test fun aPendingRescueCanBeKeptSavedOrDiscardedAndNeverBlocksExport() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val scope = MainScope()
            val directory = File(activity.filesDir, "notes-rescue").apply { mkdirs() }
            val backup = File(directory, "notes-backup-1.tmp").apply { writeText("earlier") }
            val partial = File(directory, "notes-partial-2.part").apply { writeText("ear") }
            var choice = 0
            var asked = 0
            val ask: (() -> Unit, () -> Unit, () -> Unit) -> Unit = { save, discard, keep ->
                asked++
                listOf(keep, save, discard)[choice]()
            }
            Documents(activity, scope, {}, ask) { _, _ -> error("Unexpected import") }.use { documents ->
                fun export(name: String): Intent {
                    documents.exportNotes(name, archive(activity, name))
                    return started(activity)
                }
                assertEquals("a.zip", export("a.zip").getStringExtra(Intent.EXTRA_TITLE))
                assertTrue(backup.exists())

                choice = 1
                val rescue = export("b.zip")
                assertEquals("recovered.omninotes.zip", rescue.getStringExtra(Intent.EXTRA_TITLE))
                shadowOf(activity).receiveResult(rescue, Activity.RESULT_CANCELED, Intent())
                assertTrue(backup.exists())

                choice = 2
                assertEquals("c.zip", export("c.zip").getStringExtra(Intent.EXTRA_TITLE))
                assertTrue(!backup.exists())

                // A half-written copy is not a rescue.
                assertEquals("d.zip", export("d.zip").getStringExtra(Intent.EXTRA_TITLE))
                assertEquals(3, asked)
                assertTrue(partial.exists())
            }
            scope.cancel()
        }
    }

    @Test fun aFailedWriteBackOffersThatDocumentsOriginalNotAnOlderBackup() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val scope = MainScope()
            val directory = File(activity.filesDir, "notes-rescue").apply { mkdirs() }
            val older = File(directory, "notes-backup-1.tmp").apply {
                writeText("original-A")
                setLastModified(1_000)
            }
            val broken = Uri.parse("content://example.org/b.zip")
            val elsewhere = Uri.parse("content://example.org/recovered.zip")
            var reads = 0
            shadowOf(activity.contentResolver).registerInputStreamSupplier(broken) {
                (if (reads++ == 0) "original-B" else "").byteInputStream()
            }
            shadowOf(activity.contentResolver).registerOutputStreamSupplier(broken) {
                object : OutputStream() {
                    override fun write(byte: Int) = throw IOException("full")
                }
            }
            val saved = ByteArrayOutputStream()
            shadowOf(activity.contentResolver).registerInputStreamSupplier(elsewhere) { "".byteInputStream() }
            shadowOf(activity.contentResolver).registerOutputStreamSupplier(elsewhere) { saved }
            val notices = mutableListOf<String>()
            Documents(activity, scope, { notices += it }) { _, _ -> error("Unexpected import") }.use { documents ->
                documents.exportNotes("b.zip", archive(activity, "new"))
                shadowOf(activity).receiveResult(started(activity), Activity.RESULT_OK, Intent().setData(broken))
                val rescue = started(activity)
                assertEquals("recovered.omninotes.zip", rescue.getStringExtra(Intent.EXTRA_TITLE))
                shadowOf(activity).receiveResult(rescue, Activity.RESULT_OK, Intent().setData(elsewhere))
                settle { notices.any { it.contains("已另存") } }
                assertEquals("original-B", saved.toString("UTF-8"))
                assertEquals("original-A", older.readText())
                assertEquals(listOf(older.name), directory.list()!!.toList())
            }
            scope.cancel()
        }
    }

    @Test fun createDocumentWritesUtf8MarkdownToChosenUri() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val scope = MainScope()
            val uri = Uri.parse("content://example.org/notes")
            val output = ByteArrayOutputStream()
            shadowOf(activity.contentResolver).registerOutputStream(uri, output)
            val notices = mutableListOf<String>()
            val markdown = "# 研读摘录\n\n第 2 页 · 架构图\n"
            Documents(activity, scope, { notices += it }) { _, _ -> error("Unexpected import") }.use { documents ->
                documents.export("研读摘录", markdown)
                documents.export("另一个摘录", "另一次保存")
                assertTrue(notices.single().contains("当前导出"))
                notices.clear()
                var launch: Intent? = null
                settle {
                    launch = shadowOf(activity).nextStartedActivityForResult?.intent
                    launch != null
                }
                val intent = requireNotNull(launch)
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
                assertEquals("text/markdown", intent.type)
                assertEquals("研读摘录.md", intent.getStringExtra(Intent.EXTRA_TITLE))
                shadowOf(activity).receiveResult(intent, Activity.RESULT_OK, Intent().setData(uri))
                settle { notices.isNotEmpty() }
                assertTrue(notices.single().contains("已导出"))
                assertEquals(markdown, output.toString("UTF-8"))
            }
            scope.cancel()
        }
    }
}
