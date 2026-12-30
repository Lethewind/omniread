package dev.lethewind.omniread.omnipack

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.core.view.descendants
import dev.lethewind.omniread.Kind
import dev.lethewind.omniread.R
import dev.lethewind.omniread.ReadingDesk
import dev.lethewind.omniread.receiveBooks
import androidx.activity.ComponentActivity
import dev.lethewind.omniread.Progress
import dev.lethewind.omniread.ReadingStore
import dev.lethewind.omniread.SamplePageShadow
import dev.lethewind.omniread.SamplePdfShadow
import dev.lethewind.omniread.ShelfState
import dev.lethewind.omniread.library.BookLibrary
import dev.lethewind.omniread.library.archive
import dev.lethewind.omniread.library.image
import dev.lethewind.omniread.importIntent
import dev.lethewind.omniread.studyDirectory
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
@Config(shadows = [SamplePdfShadow::class, SamplePageShadow::class])
class PackImportTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val library by lazy { BookLibrary(app) }
    private val root get() = File(app.filesDir, "library")
    private fun stored() = root.listFiles().orEmpty().map { it.name }

    private fun source(bytes: ByteArray, name: String = "paper.omnipack") =
        Uri.fromFile(File(app.cacheDir, name).apply { writeBytes(bytes) })

    private fun import(bytes: ByteArray, name: String = "paper.omnipack", notices: MutableList<String> = mutableListOf()) =
        runBlocking { library.importFile(source(bytes, name), notice = notices::add) }

    private fun refused(block: () -> Unit): PackRefused = try {
        block()
        throw AssertionError("应当拒收")
    } catch (expected: PackRefused) {
        expected
    }

    private fun sidecars(id: String = Sample.id) = PackStore.load(File(root, id), id)

    private fun switchPacks(on: Boolean) = runBlocking {
        val store = ReadingStore.shared(app)
        store.load()
        store.update { it.copy(omniPack = on) }
    }

    @Test fun validPackBecomesAnOrdinaryPdfBookNamedByItsPaper() {
        val notices = mutableListOf<String>()
        val book = import(Sample.bytes, "空间阅读.omnipack", notices)
        assertEquals(Sample.id, book.id)
        assertEquals("空间阅读", book.title)
        assertEquals(Kind.PDF, book.kind)
        assertEquals(3, book.pageCount)
        assertArrayEquals(Sample.pdf, book.file.readBytes())
        assertTrue(notices.isEmpty())
        assertEquals(listOf(Sample.id), stored())
        assertNotNull(sidecars().layout)
        assertNotNull(sidecars().brief)
        assertFalse(File(root, "${book.id}/content").exists())
    }

    @Test fun hostileAndCorruptPacksAreRefusedWithAReasonAndLeaveNothing() {
        for ((case, bytes) in hostilePacks()) {
            val refusal = refused { import(bytes) }
            assertTrue("$case ${refusal.message}", refusal.message!!.startsWith("无法导入 OmniPack"))
            val expected = when (case) { "pdf_hash" -> "pdf"; "manifest" -> "manifest"; else -> "structure" }
            assertEquals(case, expected, refusal.code)
            assertTrue("$case 残留 ${stored()}", stored().isEmpty())
        }
        assertTrue(app.filesDir.walkTopDown().none { it.name.endsWith("memory-brief.json") || it.name == "x" })
    }

    @Test fun declaredHashMustMatchTheCopiedContainer() = runBlocking {
        // External documents are never taken from the app's private directories.
        val uri = Uri.fromFile(temp.newFile("sent.omnipack").apply { writeBytes(Sample.bytes) })
        val view = Intent(Intent.ACTION_VIEW, uri).putExtra(OmniPack.EXTRA_SHA256, "0".repeat(64))
        assertEquals("sha256", refused { runBlocking { library.importIntent(app, view) {} } }.code)
        assertTrue(stored().isEmpty())
        view.putExtra(OmniPack.EXTRA_SHA256, sha(Sample.bytes).uppercase())
        assertEquals(Sample.id, library.importIntent(app, view) {}.id)
    }

    @Test fun aBadSidecarDegradesAloneAndIsReported() {
        val cases = listOf(
            Triple(pack(layout = "{}".toByteArray()), "版面结构", false to true),
            Triple(pack(brief = String(Sample.brief).replace("\"space\":\"work\"", "\"space\":\"Health \"")
                .replace("\"space\": \"work\"", "\"space\": \"Health \"").toByteArray()), "知识简报", true to false),
        )
        for ((bytes, word, present) in cases) {
            root.deleteRecursively()
            val notices = mutableListOf<String>()
            assertEquals(Sample.id, import(bytes, notices = notices).id)
            assertTrue(notices.single(), word in notices.single())
            assertEquals(present, (sidecars().layout != null) to (sidecars().brief != null))
        }
        root.deleteRecursively()
        val notices = mutableListOf<String>()
        import(pack(layout = "[]".toByteArray(), brief = "[]".toByteArray()), notices = notices)
        assertEquals(Sidecars(), sidecars())
        assertTrue("版面结构和知识简报" in notices.single())
    }

    @Test fun packAttachesToTheSamePdfAndUpdatesAtomicallyWithoutTouchingStudyData() = runBlocking {
        val plain = import(Sample.pdf, "原始.pdf")
        assertEquals(Sidecars(), sidecars())
        val study = File(app.studyDirectory(plain).apply { mkdirs() }, "study-note.png").apply { writeText("kept") }
        val store = ReadingStore.shared(app)
        store.load()
        store.changeBook(plain.id) { it.copy(page = 2, bookmarks = setOf(1)) }
        val before = store.state.reading(plain.id)

        val attached = import(Sample.bytes, "新名字.omnipack")
        assertEquals(plain.copy(pack = true), attached)
        assertNotNull(sidecars().layout)
        assertEquals("work", sidecars().brief!!.space)
        val first = PackStore.current(File(root, plain.id))!!

        import(pack(brief = String(Sample.brief).replace("work", "lab").toByteArray()))
        assertEquals("lab", sidecars().brief!!.space)
        assertFalse(first.exists())

        // A later pack with one broken sidecar keeps the good copy of that one.
        import(pack(layout = "{}".toByteArray()))
        assertNotNull(sidecars().layout)
        assertEquals("work", sidecars().brief!!.space)

        // A refused pack changes nothing.
        val current = PackStore.current(File(root, plain.id))
        refused { import(hostilePacks().getValue("trailing")) }
        assertEquals(current, PackStore.current(File(root, plain.id)))

        assertEquals("kept", study.readText())
        assertEquals(before, store.state.reading(plain.id))
        assertEquals(listOf(plain.id), stored())
        assertEquals("原始", runBlocking { library.books() }.single { !it.sample }.title)
    }

    @Test fun ordinaryArchivesKeepTheirBehaviour() {
        val nested = archive(
            "x/manifest.sha256" to "omnipaper.manifest.v1".toByteArray(), "x/paper.pdf" to Sample.pdf,
            "x/layout-ast.json" to Sample.layout, "page.png" to image(40),
        )
        assertEquals(Kind.COMIC, import(nested, "漫画.cbz").kind)
        val unrelated = archive("manifest.sha256" to "other".toByteArray(), "page.png" to image(41))
        assertEquals(Kind.COMIC, import(unrelated, "漫画2.zip").kind)
        // Recognised by content even without the extension.
        assertEquals(Sample.id, import(Sample.bytes, "renamed.zip").id)
    }

    @Test fun switchedOffRefusesNewPacksAndSwitchedOnImportsThemAgain() {
        switchPacks(false)
        val refusal = refused { import(Sample.bytes) }
        assertEquals("disabled", refusal.code)
        assertTrue("设置" in refusal.message!!)
        assertEquals("disabled", refused { import(Sample.bytes, "renamed.zip") }.code)
        assertTrue(stored().isEmpty())
        assertEquals(Kind.PDF, import(Sample.pdf, "plain.pdf").kind)
        assertEquals(Kind.COMIC, import(archive("page.png" to image(40)), "comic.cbz").kind)
        switchPacks(true)
        import(Sample.bytes)
        assertNotNull(sidecars().layout)
    }

    @Test fun switchDefaultsOnForExistingReadingRecords() {
        val json = Json { ignoreUnknownKeys = true }
        assertTrue(json.decodeFromString<ShelfState>("{\"progress\":{}}").omniPack)
        val off = json.encodeToString(ShelfState.serializer(), ShelfState(omniPack = false))
        assertFalse(json.decodeFromString<ShelfState>(off).omniPack)
        assertEquals(Progress(), json.decodeFromString<ShelfState>(off).reading("x"))
    }

    @Test fun payloadOverAHundredMegabytesImportsByStreaming() = runBlocking {
        val file = File(app.cacheDir, "large.omnipack")
        val id = largePack(file, 101L shl 20)
        val book = library.importFile(Uri.fromFile(file))
        assertEquals(id, book.id)
        assertEquals(101L shl 20, book.file.length())
        assertNotNull(sidecars(id).layout)
        file.delete()
        Unit
    }

    @Test fun manifestAnnouncesTheContractVersionAndAcceptsPackFiles() {
        val info = app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA)
        assertEquals(1, info.metaData.getInt(OmniPack.META_VERSION))
    }

    @Test fun refusalReasonReachesTheReaderThroughTheExternalIntent() {
        val document = Uri.parse("content://example.documents/files/paper.omnipack")
        shadowOf(app.contentResolver).registerInputStream(document, hostilePacks().getValue("extra_entry").inputStream())
        val launch = Intent(Intent.ACTION_VIEW, document).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        Robolectric.buildActivity(ComponentActivity::class.java, launch).setup().use { controller ->
            val host = controller.get()
            host.setTheme(R.style.Theme_OmniRead)
            host.receiveBooks(null)
            host.setContentView(ReadingDesk(host))
            controller.windowFocusChanged(true)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (ShadowToast.getTextOfLatestToast()?.startsWith("无法导入 OmniPack") != true) {
                shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
                check(System.nanoTime() < deadline) { "未见拒收原因：${ShadowToast.getTextOfLatestToast()}" }
                Thread.sleep(10)
            }
            assertTrue(stored().none { it.length == 64 })
        }
    }

    @Test fun settingsDialogTurnsPackSupportOffAndOnAgain() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val host = controller.get()
            host.setTheme(R.style.Theme_OmniRead)
            val desk = ReadingDesk(host)
            host.setContentView(desk)
            val store = ReadingStore.shared(app)
            fun await(find: () -> View?): View {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (true) {
                    shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
                    find()?.let { return it }
                    check(System.nanoTime() < deadline) { "界面等待超时" }
                    Thread.sleep(10)
                }
            }
            fun views() = desk.descendants
            await { views().firstOrNull { it.contentDescription?.startsWith("设置，") == true } }.performClick()
            val title = await { views().filterIsInstance<TextView>().firstOrNull { it.text.toString() == "OmniPack 论文包" } }
            val card = title.parent.parent as View
            assertTrue(card.isSelected)
            card.performClick()
            assertFalse(card.isSelected)
            assertFalse(store.state.omniPack)
            assertEquals("disabled", refused { import(Sample.bytes) }.code)
            card.performClick()
            assertTrue(card.isSelected && store.state.omniPack)
            assertEquals(Sample.id, import(Sample.bytes).id)
        }
    }

    @Test fun theSwitchFollowsTheSettingsDrawerSaveAndCancel() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val host = controller.get()
            host.setTheme(R.style.Theme_OmniRead)
            val desk = ReadingDesk(host)
            host.setContentView(desk)
            val store = ReadingStore.shared(app)
            fun await(find: () -> View?): View {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (true) {
                    shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
                    find()?.let { return it }
                    check(System.nanoTime() < deadline) { "界面等待超时" }
                    Thread.sleep(10)
                }
            }
            fun text(value: String) =
                await { desk.descendants.filterIsInstance<TextView>().firstOrNull { it.text.toString() == value } }
            fun toggleThen(button: String) {
                await { desk.descendants.firstOrNull { it.contentDescription?.startsWith("设置，") == true } }.performClick()
                (text("OmniPack 论文包").parent.parent as View).performClick()
                text(button).performClick()
                shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            }
            toggleThen("取消")
            assertTrue(store.state.omniPack)
            toggleThen("保存")
            assertFalse(store.state.omniPack)
            toggleThen("取消")
            assertFalse(store.state.omniPack)
        }
    }
}
