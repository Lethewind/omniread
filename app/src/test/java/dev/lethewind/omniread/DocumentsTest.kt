package dev.lethewind.omniread

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import java.io.ByteArrayOutputStream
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
