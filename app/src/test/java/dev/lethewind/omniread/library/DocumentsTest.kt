package dev.lethewind.omniread.library

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import dev.lethewind.omniread.Kind
import dev.lethewind.omniread.ReadingStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
class DocumentsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val library by lazy { BookLibrary(app) }
    private val tree = DocumentsContract.buildTreeDocumentUri("example.documents", "root")

    private data class Row(
        val id: String,
        val name: String,
        val type: String = Document.MIME_TYPE_DIR,
        val file: File? = null,
    )

    private fun installProvider(badLastFile: Boolean = false, extra: Map<String, ByteArray> = emptyMap()) {
        fun file(id: String, name: String, mime: String, data: ByteArray): Row {
            val path = File(app.cacheDir, id).apply { writeBytes(data) }
            return Row(id, name, mime, path)
        }
        val root = Row("root", "相册")
        val folder = Row("nested", "子目录")
        val rows = mapOf(
            "root" to listOf(
                file("ten", "p10.png", "image/png", image(100)),
                folder,
                file("two", "p2.png", "image/png", image(40)),
                file("hidden", ".cover.png", "image/png", byteArrayOf(0)),
                file("other", "note.txt", "text/plain", byteArrayOf(0)),
                file("icon", "icon.svg", "image/svg+xml", byteArrayOf(0)),
            ) + extra.entries.map { file(it.key, it.key, "application/octet-stream", it.value) },
            "nested" to listOf(
                root,
                file("single", "图", "image/png", image(55)),
                file("cbz", "A.cbz", "application/octet-stream", archive("1.png" to image(75))),
                file("pdf", "B.pdf", "application/pdf", if (badLastFile) byteArrayOf(1) else pdf()),
            ),
        )
        val documents = rows.values.flatten().associateBy { it.id }
        val provider = object : ContentProvider() {
            override fun onCreate() = true

            override fun query(
                uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?,
            ): Cursor {
                val id = DocumentsContract.getDocumentId(uri)
                val values = if (uri.lastPathSegment == "children") rows.getValue(id)
                    else listOf(documents.getValue(id))
                val columns = arrayOf(
                    Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
                )
                return MatrixCursor(columns).apply {
                    for (row in values) addRow(arrayOf<Any?>(row.id, row.name, row.type, row.file?.length()))
                }
            }

            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val file = documents.getValue(DocumentsContract.getDocumentId(uri)).file
                return ParcelFileDescriptor.open(requireNotNull(file), ParcelFileDescriptor.MODE_READ_ONLY)
            }

            override fun getType(uri: Uri) = documents.getValue(DocumentsContract.getDocumentId(uri)).type
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = tree.authority })
        ShadowContentResolver.registerProviderInternal(tree.authority, provider)
    }

    @Test
    @Config(shadows = [PdfFixtureRenderer::class, PdfFixturePage::class])
    fun importsOneAlbumPerFolderAndNestedBooksWithoutFollowingCycles() = runBlocking {
        installProvider()
        val books = library.importTree(tree)
        assertEquals(listOf("相册", "子目录", "A", "B"), books.map { it.title })
        assertEquals(Kind.PDF, books.last().kind)
        library.openComic(books[0]).use {
            assertEquals(2, it.count)
            assertEquals(40, it.size(0).width)
            assertEquals(100, it.size(1).width)
        }
        library.openComic(books[1]).use { assertEquals(55, it.size(0).width) }
        assertEquals(books, library.importTree(tree))
        val single = DocumentsContract.buildDocumentUriUsingTree(tree, "cbz")
        assertEquals(books[2], library.importFile(single))
    }

    @Test
    @Config(shadows = [PdfFixtureRenderer::class, PdfFixturePage::class])
    fun aRefusedPackIsSkippedAndTheRestOfTheFolderImports() = runBlocking {
        installProvider(extra = mapOf("broken.omnipack" to byteArrayOf(1, 2, 3)))
        val notices = mutableListOf<String>()
        val books = library.importTree(tree, notices::add)
        assertEquals(listOf("相册", "子目录", "A", "B"), books.map { it.title })
        assertTrue(notices.single(), "broken.omnipack" in notices.single())
        assertEquals(books.map { it.id }.toSet(), File(app.filesDir, "library").list().orEmpty().toSet())
    }

    @Test
    @Config(shadows = [PdfFixtureRenderer::class, PdfFixturePage::class])
    fun withPacksSwitchedOffAFolderStillImportsItsOtherBooks() = runBlocking {
        val settings = ReadingStore.shared(app)
        settings.load()
        settings.update { it.copy(omniPack = false) }
        try {
            installProvider(extra = (1..5).associate { "p$it.omnipack" to byteArrayOf(it.toByte()) })
            val notices = mutableListOf<String>()
            assertEquals(4, library.importTree(tree, notices::add).size)
            val notice = notices.single()
            assertTrue(notice, "5 个文件" in notice && "p1.omnipack" in notice && "关闭" in notice)
        } finally {
            settings.update { it.copy(omniPack = true) }
        }
    }

    @Test
    fun badNestedFileRollsBackAlbumsAndComics() = runBlocking {
        installProvider(badLastFile = true)
        assertTrue(runCatching { library.importTree(tree) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(File(app.filesDir, "library").list().orEmpty().isEmpty())
    }
}
