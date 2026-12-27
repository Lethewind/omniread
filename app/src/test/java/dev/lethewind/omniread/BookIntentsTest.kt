package dev.lethewind.omniread

import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import android.widget.GridView
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import dev.lethewind.omniread.comic.ComicReader
import dev.lethewind.omniread.library.BookLibrary
import dev.lethewind.omniread.library.archive
import dev.lethewind.omniread.library.image
import dev.lethewind.omniread.library.pdf
import dev.lethewind.omniread.study.StudyReader
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
class BookIntentsTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val document = Uri.parse("content://example.documents/files/图书%20A.cbz")
    private val link = Uri.parse("omniread://open")
    private fun deep(uri: Uri) = link.buildUpon().appendQueryParameter("uri", uri.toString()).build()
    private fun view(uri: Uri? = null) = Intent(Intent.ACTION_VIEW, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    @Test @Suppress("DEPRECATION")
    fun mergedManifestResolvesCustomLinkAndAllDocumentTypes() {
        fun resolves(intent: Intent) {
            val targets = app.packageManager.queryIntentActivities(intent.setPackage(app.packageName),
                PackageManager.MATCH_DEFAULT_ONLY)
            assertTrue(targets.any { it.activityInfo.exported && it.activityInfo.name == MainActivity::class.java.name })
        }
        resolves(view(deep(document)).addCategory(Intent.CATEGORY_BROWSABLE))
        for (type in listOf("application/pdf", "application/vnd.comicbook+zip", "application/zip")) {
            resolves(view().setDataAndType(deep(document), type))
            resolves(view().setDataAndType(document, type))
            resolves(view().setDataAndType(Uri.fromFile(temp.newFile()), type))
            resolves(view().setType(type))
        }
    }

    @Test fun acceptsDataEncodedQueryClipAndStreamWithoutFollowingAnotherIntent() {
        assertEquals(document, app.bookUri(view(document)))
        assertEquals(document, app.bookUri(view(deep(document))))
        assertEquals(document, app.bookUri(view(link).apply { clipData = ClipData.newRawUri(null, document) }))
        assertEquals(document, app.bookUri(view().putExtra(Intent.EXTRA_STREAM, document)))
        assertEquals(document, app.bookUri(view(link).putExtra(Intent.EXTRA_STREAM, document)))
        val file = temp.newFile("漫画.zip")
        assertEquals(Uri.fromFile(file), app.bookUri(view(deep(Uri.fromFile(file))).setFlags(0)))
    }

    @Test fun rejectsUnsupportedMissingPrivateAndUngrantedDocuments() {
        val privateFile = File(app.filesDir, "private.pdf").apply { writeBytes(pdf()) }
        val invalid = listOf(
            Intent(Intent.ACTION_SEND, document), view(document).setFlags(0),
            view(deep(document)).setFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            view(Uri.parse("https://example.org/p.pdf")), view(Uri.fromFile(privateFile)),
            view(deep(Uri.parse("file:///missing.pdf"))), view(Uri.parse("omniread://other")),
            view(deep(Uri.parse("javascript:open"))), view(Uri.parse("content:///empty")),
            view().putExtra(Intent.EXTRA_STREAM, "other"), view(link),
        )
        invalid.forEach { assertNull(app.bookUri(it)) }
    }

    @Test @Config(qualifiers = "zh-rCN-w1360dp-h860dp-land-mdpi",
        shadows = [SamplePdfShadow::class, SamplePageShadow::class])
    fun coldAndWarmViewsOpenPrivateComicThenPdfAndBadGrantKeepsReader() {
        val data = archive("1.png" to image(120), "2.png" to image(80))
        shadowOf(app.contentResolver).registerInputStream(document, data.inputStream())
        val launch = view(deep(document)).apply { clipData = ClipData.newRawUri(null, document) }
        Robolectric.buildActivity(ComponentActivity::class.java, launch).setup().use { controller ->
            val host = controller.get()
            host.setTheme(R.style.Theme_OmniRead)
            host.receiveBooks(null)
            val desk = ReadingDesk(host)
            host.setContentView(desk)
            controller.windowFocusChanged(true)
            fun await(condition: () -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
                do {
                    shadowOf(Looper.getMainLooper()).idleFor(30, TimeUnit.MILLISECONDS)
                    if (condition()) return
                    Thread.sleep(10)
                } while (System.nanoTime() < deadline)
                error("打开超时，提示 ${ShadowToast.getTextOfLatestToast()}")
            }
            fun reader() = desk.descendants.filterIsInstance<Reader>().singleOrNull()
            val store = ReadingStore.shared(app)
            await { reader() is ComicReader && store.state.progress.values.any { it.total == 2 } }
            val comic = runBlocking { BookLibrary(app).books().single { !it.sample } }
            assertEquals(2, comic.pageCount)
            assertTrue(comic.file.readBytes().contentEquals(data))
            val paper = temp.newFile("研究.pdf").apply { writeBytes(pdf()) }
            controller.newIntent(view().setDataAndType(Uri.fromFile(paper), "application/pdf"))
            await { reader() is StudyReader && store.state.progress.values.any { it.total == 3 } }
            val opened = reader()
            controller.newIntent(view(document).setFlags(0))
            await { ShadowToast.getTextOfLatestToast()?.contains("重新授权") == true }
            assertEquals(opened, reader())
            assertTrue(paper.delete())
            val added = runBlocking { BookLibrary(app).books().filterNot { it.sample } }
            assertEquals(2, added.size)
            assertNotNull(added.single { it.kind == Kind.PDF && it.file.isFile })
            fun tap(label: String) {
                val text = desk.descendants.filterIsInstance<TextView>().last { it.text == label || it.contentDescription == label }
                val target = generateSequence(text as android.view.View) { it.parent as? android.view.View }.first { it.isClickable }
                assertTrue(target.performClick())
                shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
            }
            tap("返回书架")
            val shelf = desk.descendants.filterIsInstance<GridView>().first()
            fun coversLoaded(count: Int) = shelf.descendants.filterIsInstance<ImageView>().count { it.drawable != null } == count
            await { coversLoaded(4) }
            tap("管理")
            tap(comic.title)
            tap("删除图书")
            await { !comic.file.exists() && comic.id !in store.state.progress && coversLoaded(3) }
            assertFalse(comic.file.exists())
            assertEquals(2, runBlocking { BookLibrary(app).books().count { it.sample } })
        }
    }
}
