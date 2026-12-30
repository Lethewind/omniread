package dev.lethewind.omniread.omnipack

import android.net.Uri
import dev.lethewind.omniread.Region
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class NotesArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val doc = "a".repeat(64)
    private val header = NotesHeader(doc, "标题", "work", "topic-1")
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 13, 10, 26, 10, 1, 2, 3)

    private fun notes(crop: File? = null) = listOf(
        ArchivedNote("n1", 0, "p0_b1", 0, Region(.1f, .2f, .3f, .4f), "原文", "批注\n第二行", crop),
        ArchivedNote("n2", 2, "page", 0, Region(0f, 0f, 1f, 1f), "", "整页"),
    )

    private fun written(crop: File? = null) = temp.newFile().also { NotesArchive.write(it, header, notes(crop), 7) }
    private fun read(file: File, sha: String = doc) = NotesArchive.read(file, sha, 3, temp.newFolder()).notes
    private fun entries(file: File) = ZipInputStream(file.inputStream()).use { zip ->
        generateSequence { zip.nextEntry }.map { it.name to zip.readBytes() }.toList()
    }

    @Test fun roundTripKeepsEveryFieldAndPicture() {
        val crop = temp.newFile("crop.png").apply { writeBytes(png) }
        val file = written(crop)
        val read = read(file)
        assertEquals(notes().map { it.copy(crop = null) }, read.map { it.copy(crop = null) })
        assertArrayEquals(png, read.first().crop!!.readBytes())
        assertEquals(setOf("notes.json", "crops/n1.png", "manifest.sha256"), entries(file).map { it.first }.toSet())
    }

    @Test fun anotherDocumentIsRefused() {
        val refusal = assertThrows(NotesRefused::class.java) { read(written(), "b".repeat(64)) }
        assertTrue("另一篇" in refusal.message!!)
    }

    @Test fun hostileArchivesAreRefused() {
        val base = entries(written())
        fun rebuilt(list: List<Pair<String, ByteArray>>) = zip(list)
        /** A consistent manifest, so that the notes themselves are what fails. */
        fun resigned(change: (String) -> String): ByteArray {
            val json = change(String(base.first { it.first == "notes.json" }.second)).toByteArray()
            val listing = manifest(mapOf("notes.json" to (sha(json) to json.size.toLong())))
            return rebuilt(listOf("notes.json" to json, "manifest.sha256" to listing))
        }
        val hostile = mapOf(
            "traversal" to rebuilt(base + ("../x" to png)),
            "crop_traversal" to rebuilt(base + ("crops/../x.png" to png)),
            "absolute" to rebuilt(base + ("/notes.json" to png)),
            "backslash" to rebuilt(base + ("crops\\x.png" to png)),
            "extra" to rebuilt(base + ("extra" to png)),
            "duplicate" to rebuilt(base + ("notes.jsoX" to png)).patch("notes.jsoX", "notes.json")
                .patch("notes.jsoX", "notes.json"),
            "unlisted" to rebuilt(base + ("crops/z.png" to png)),
            "hash" to rebuilt(base.map { if (it.first == "notes.json") it.first to it.second + ' '.code.toByte() else it }),
            "local_name" to rebuilt(base).patch("notes.json", "notes.jsoN"),
            "prefix" to "x".toByteArray() + rebuilt(base),
            "trailing" to rebuilt(base) + byteArrayOf(0),
            "comment" to zip(base, comment = "c"),
            "truncated" to rebuilt(base).copyOf(40),
            "schema" to resigned { it.replace("omninotes.v1", "omninotes.v9") },
            "health" to resigned { it.replace("\"work\"", "\"health\"") },
            "page" to resigned { it.replace("\"page_index\":2", "\"page_index\":3") },
            "box" to resigned { it.replace("[0.0,0.0,1.0,1.0]", "[0.0,0.0,2.0,1.0]") },
            "ids" to resigned { it.replace("\"n2\"", "\"n1\"") },
            "crop_missing" to resigned { it.replace("\"crop_image_entry\":\"\"", "\"crop_image_entry\":\"crops/n9.png\"") },
        )
        for ((case, bytes) in hostile) {
            val file = temp.newFile(case).apply { writeBytes(bytes) }
            assertThrows(case, NotesRefused::class.java) { read(file) }
        }
    }

    @Test fun aFailedWriteLeavesTheExistingFileAlone() {
        val destination = temp.newFile("keep.omninotes.zip").apply { writeText("earlier") }
        val huge = listOf(notes().first().copy(comment = "字".repeat(3 shl 20)))
        assertThrows(NotesRefused::class.java) { NotesArchive.write(destination, header, huge) }
        assertEquals("earlier", destination.readText())
        val app = RuntimeEnvironment.getApplication()
        assertThrows(Exception::class.java) {
            NotesArchive.deliver(app.contentResolver, File(temp.root, "missing"), Uri.fromFile(destination), temp.root)
        }
        assertEquals("earlier", destination.readText())
        NotesArchive.deliver(app.contentResolver, written(), Uri.fromFile(destination), temp.root)
        assertEquals(2, read(destination).size)
        assertTrue(temp.root.listFiles()!!.none { it.name.startsWith(".notes-") })
    }

    /** A content:// document held in memory, with scripted failures. */
    private inner class Provided(
        var content: ByteArray = "earlier".toByteArray(),
        private val failRead: Boolean = false,
        /** One entry per write; a failing write truncates and keeps only its first bytes. */
        private val failures: ArrayDeque<Throwable?> = ArrayDeque(),
    ) {
        val uri: Uri = Uri.parse("content://notes.test/archive")
        val scratch: File = temp.newFolder()
        var writes = 0
        val resolver = RuntimeEnvironment.getApplication().contentResolver.also { resolver ->
            shadowOf(resolver).registerInputStreamSupplier(uri) {
                if (!failRead) content.inputStream() else object : InputStream() {
                    private var sent = 0
                    override fun read(): Int = if (sent++ < 3) 'e'.code else throw IOException("read")
                }
            }
            shadowOf(resolver).registerOutputStreamSupplier(uri) {
                writes++
                val failure = failures.removeFirstOrNull()
                content = ByteArray(0)
                object : OutputStream() {
                    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)
                    override fun write(data: ByteArray, offset: Int, count: Int) {
                        if (failure != null) {
                            content += data.copyOfRange(offset, offset + minOf(count, 2))
                            throw failure
                        }
                        content += data.copyOfRange(offset, offset + count)
                    }
                }
            }
        }

        fun deliver() = NotesArchive.deliver(resolver, written(), uri, scratch)
    }

    @Test fun anyFailedWriteToAProviderRestoresTheEarlierArchive() {
        for (failure in listOf(IOException("full"), IllegalStateException("provider"), SecurityException("revoked"))) {
            val target = Provided(failures = ArrayDeque(listOf(failure)))
            assertSame(failure, assertThrows(Throwable::class.java) { target.deliver() })
            assertEquals("earlier", String(target.content))
            assertTrue(target.scratch.list()!!.isEmpty())
        }
    }

    @Test fun theOnlyCopySurvivesAFailedRestore() {
        val target = Provided(failures = ArrayDeque(listOf(IOException("full"), IOException("still full"))))
        val error = assertThrows(IOException::class.java) { target.deliver() }
        assertEquals("earlier", target.scratch.listFiles()!!.single().readText())
        assertTrue(error is NotesNotRestored)
    }

    @Test fun aBackupTakesItsNameOnlyOnceFullyWritten() {
        val target = Provided()
        var during = emptyList<String>()
        shadowOf(target.resolver).registerInputStreamSupplier(target.uri) {
            object : InputStream() {
                private var sent = 0
                override fun read(): Int = if (sent++ == 0) 'e'.code else -1
                override fun read(data: ByteArray, offset: Int, count: Int): Int {
                    // The second call finds part of the backup already on disk.
                    if (sent > 0) during = target.scratch.list()!!.toList()
                    val byte = read()
                    if (byte >= 0) data[offset] = byte.toByte()
                    return if (byte < 0) -1 else 1
                }
            }
        }
        target.deliver()
        assertTrue(during.toString(), during.isNotEmpty() && during.none { it.startsWith("notes-backup-") })
        assertTrue(target.scratch.list()!!.isEmpty())
    }

    /** A provider that cannot open its document for reading, and may or may not state its size. */
    private fun unreadable(size: Long?): Provided {
        val target = Provided(content = ByteArray(0))
        shadowOf(target.resolver).registerInputStreamSupplier(target.uri) {
            object : InputStream() {
                override fun read(): Int = throw java.io.FileNotFoundException("not yet created")
            }
        }
        val provider = object : android.content.ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?) =
                android.database.MatrixCursor(arrayOf(android.provider.OpenableColumns.SIZE)).apply {
                    addRow(arrayOf<Any?>(size))
                }
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
            override fun update(uri: Uri, values: android.content.ContentValues?, selection: String?,
                args: Array<out String>?) = 0
        }
        provider.attachInfo(RuntimeEnvironment.getApplication(),
            android.content.pm.ProviderInfo().apply { authority = target.uri.authority })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(target.uri.authority, provider)
        return target
    }

    @Test fun anUnreadableButEmptyDocumentIsWritten() {
        val target = unreadable(0)
        target.deliver()
        assertEquals(1, target.writes)
        assertTrue(target.content.isNotEmpty())
        assertTrue(target.scratch.list()!!.isEmpty())
    }

    @Test fun anUnreadableDocumentOfUnknownOrNonZeroSizeIsLeftAlone() {
        for (size in listOf(null, 7L)) {
            val target = unreadable(size)
            assertThrows(NotesRefused::class.java) { target.deliver() }
            assertEquals(0, target.writes)
        }
    }

    @Test fun nothingIsWrittenWhenTheEarlierContentCannotBeRead() {
        val target = Provided(failRead = true)
        assertThrows(IOException::class.java) { target.deliver() }
        assertEquals(0, target.writes)
        assertEquals("earlier", String(target.content))
    }

    @Test fun exportTimeIsReadButNeverLiesInTheFuture() {
        assertEquals(7L, NotesArchive.read(written(), doc, 3, temp.newFolder()).exportedAt)
        val future = temp.newFile().also { NotesArchive.write(it, header, notes(), Long.MAX_VALUE) }
        assertTrue(NotesArchive.read(future, doc, 3, temp.newFolder()).exportedAt <= System.currentTimeMillis())
    }

    @Test fun anyDamagedByteInAnEntryRefusesTheWholeArchive() {
        val crop = temp.newFile("damaged.png").apply { writeBytes(png + ByteArray(5_000) { (it * 31).toByte() }) }
        val good = written(crop).readBytes()
        val listing = String(good, Charsets.ISO_8859_1)
        for (name in listOf("notes.json", "crops/n1.png", OmniPack.MANIFEST)) {
            // The first mention of a name is its local header, directly before the compressed data.
            val offset = listing.indexOf(name) + name.length + 12
            val file = temp.newFile().apply { writeBytes(good.copyOf().also { it[offset] = (it[offset].toInt() xor 0x55).toByte() }) }
            assertThrows(name, NotesRefused::class.java) { read(file) }
        }
        val cut = temp.newFile().apply { writeBytes(good.copyOf(good.size / 2)) }
        assertThrows(NotesRefused::class.java) { read(cut) }
    }
}
