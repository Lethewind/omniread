package dev.lethewind.omniread.omnipack

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import dev.lethewind.omniread.Region
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal class NotesRefused(message: String) : IOException(message)

/** The chosen document could not be put back. [backup] is the only remaining copy of what it held. */
internal class NotesNotRestored(val backup: File, cause: Throwable) : IOException("无法写回原批注包", cause)

internal data class ArchivedNote(
    val id: String, val page: Int, val blockId: String, val column: Int,
    val region: Region, val excerpt: String, val comment: String, val crop: File? = null,
)

internal data class NotesBundle(val exportedAt: Long, val notes: List<ArchivedNote>)

internal data class NotesHeader(val paperSha256: String, val title: String, val space: String, val topic: String)

/** `.omninotes.zip` (omnipaper.omninotes.v1), with the limits of the upstream decoder. */
internal object NotesArchive {
    const val SUFFIX = ".omninotes.zip"
    private const val SCHEMA = "omnipaper.omninotes.v1"
    private const val MANIFEST_SCHEMA = "omnipaper.manifest.v1"
    private const val NOTES = "notes.json"
    private const val MAX_JSON = 8L shl 20
    private const val MAX_MANIFEST = 64L shl 10
    private const val MAX_CROP = 16L shl 20
    private const val MAX_TOTAL = 80L shl 20
    private const val MAX_ENTRIES = 256
    const val MAX_BYTES = MAX_TOTAL + 65_536
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    private val BLOCK = Regex("[A-Za-z0-9_:-]{1,24}")
    private val SLUG = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private val SHA = Regex("[0-9a-f]{64}")
    private val CROP = Regex("crops/([A-Za-z0-9_-]{1,64})\\.png")
    private val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)
    private const val BACKUP = "notes-backup-"
    private const val PARTIAL = "notes-partial-"
    // Process-wide: a delivery outlives the activity that started it. Empty again after process death.
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val destinations = ConcurrentHashMap<String, Any>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    private data class Document(
        @SerialName("schema_version") val schema: String,
        @SerialName("paper_sha256") val paperSha256: String,
        @SerialName("paper_title") val title: String = "",
        val space: String,
        @SerialName("topic_slug") val topic: String,
        @SerialName("exported_at_ms") val exportedAt: Long = 0,
        val notes: List<Item>? = null,
    )

    @Serializable
    private data class Item(
        @SerialName("note_id") val id: String,
        @SerialName("page_index") val page: Int,
        @SerialName("block_id") val blockId: String,
        @SerialName("column_id") val column: Int = 0,
        @SerialName("bbox_norm") val box: List<Float>,
        val excerpt: String = "",
        val comment: String = "",
        @SerialName("crop_image_entry") val crop: String = "",
    )

    @Serializable
    private data class Manifest(@SerialName("schema_version") val schema: String, val entries: Map<String, Digest>)

    @Serializable
    private data class Digest(val sha256: String, val bytes: Long)

    fun sha256(data: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(data))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /** Writes beside [destination] and renames, so a failure leaves an earlier archive untouched. */
    fun write(destination: File, header: NotesHeader, notes: List<ArchivedNote>, now: Long = System.currentTimeMillis()) {
        var cropBytes = 0L
        var crops = 0
        val pictures = LinkedHashMap<String, File>()
        val items = notes.map { note ->
            val picture = note.crop?.takeIf { it.isFile && it.length() in PNG.size..MAX_CROP && isPng(it) }
            // Pictures are optional in the format. Those beyond its limits are left out, not the note.
            val name = if (picture != null && crops < MAX_ENTRIES - 2 && cropBytes + picture.length() <= MAX_TOTAL - MAX_JSON) {
                crops++
                cropBytes += picture.length()
                "crops/${note.id}.png".also { pictures[it] = picture }
            } else ""
            Item(note.id, note.page, note.blockId, note.column,
                listOf(note.region.left, note.region.top, note.region.right, note.region.bottom),
                note.excerpt, note.comment, name)
        }
        val document = json.encodeToString(Document(SCHEMA, header.paperSha256, header.title,
            header.space, header.topic, now, items)).toByteArray()
        if (document.size > MAX_JSON) throw NotesRefused("批注内容过多，无法导出")
        val temp = File.createTempFile(".notes-", ".tmp", destination.absoluteFile.parentFile)
        try {
            val digests = LinkedHashMap<String, Digest>()
            ZipOutputStream(temp.outputStream().buffered()).use { zip ->
                fun put(name: String, data: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(data)
                    zip.closeEntry()
                }
                fun entry(name: String, data: ByteArray) {
                    digests[name] = Digest(sha256(data), data.size.toLong())
                    put(name, data)
                }
                entry(NOTES, document)
                pictures.forEach { (name, file) -> entry(name, file.readBytes()) }
                put(OmniPack.MANIFEST, json.encodeToString(Manifest(MANIFEST_SCHEMA, digests)).toByteArray())
            }
            Files.move(temp.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun isPng(file: File) = file.inputStream().use { input ->
        val head = ByteArray(PNG.size)
        input.read(head) == PNG.size && head.contentEquals(PNG)
    }

    /**
     * Verifies everything before returning anything. Pictures are extracted into [crops] under
     * names taken from validated note ids, never from arbitrary entry paths.
     */
    fun read(file: File, docSha256: String, pageCount: Int, crops: File): NotesBundle = try {
        decode(file, docSha256, pageCount, crops)
    } catch (refused: NotesRefused) {
        throw refused
    } catch (_: IOException) {
        throw NotesRefused("批注包已损坏或不是批注包")
    } catch (_: IllegalArgumentException) {
        throw NotesRefused("批注包内容不合格")
    }

    private fun decode(file: File, docSha256: String, pageCount: Int, crops: File): NotesBundle {
        require(file.length() in 22..MAX_BYTES)
        java.io.RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(4)
            raf.readFully(head)
            require(head.contentEquals(byteArrayOf(0x50, 0x4b, 3, 4))) { "prefix data" }
            val tail = ByteArray(22)
            raf.seek(raf.length() - 22)
            raf.readFully(tail)
            require(tail[0] == 0x50.toByte() && tail[1] == 0x4b.toByte() && tail[2] == 5.toByte() &&
                tail[3] == 6.toByte() && tail[20] == 0.toByte() && tail[21] == 0.toByte()) { "comment or trailing data" }
        }
        val digests = HashMap<String, Digest>()
        var document: ByteArray? = null
        var manifest: ByteArray? = null
        val pictures = HashMap<String, File>()
        ZipFile(file).use { zip ->
            require(zip.size() <= MAX_ENTRIES)
            val names = HashSet<String>()
            var total = 0L
            for (entry in zip.entries()) {
                val name = entry.name
                require(names.add(name)) { "duplicate entry" }
                val crop = CROP.matchEntire(name)
                val limit = when {
                    name == NOTES -> MAX_JSON
                    name == OmniPack.MANIFEST -> MAX_MANIFEST
                    crop != null -> MAX_CROP
                    else -> throw NotesRefused("批注包含有多余或危险的条目")
                }
                val data = zip.getInputStream(entry).use { input ->
                    val buffer = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(32 * 1024)
                    while (true) {
                        val count = input.read(chunk)
                        if (count < 0) break
                        total += count
                        require(buffer.size() + count <= limit && total <= MAX_TOTAL) { "too large" }
                        buffer.write(chunk, 0, count)
                    }
                    buffer.toByteArray()
                }
                require(CRC32().apply { update(data) }.value == entry.crc) { "crc" }
                if (name != OmniPack.MANIFEST) digests[name] = Digest(sha256(data), data.size.toLong())
                when {
                    name == NOTES -> document = data
                    name == OmniPack.MANIFEST -> manifest = data
                    else -> {
                        require(data.size >= PNG.size && data.copyOf(PNG.size).contentEquals(PNG)) { "not PNG" }
                        pictures[name] = File(crops, "${crop!!.groupValues[1]}.png").apply { writeBytes(data) }
                    }
                }
            }
            // The local headers must name the same entries as the central directory.
            val local = ArrayList<String>()
            ZipInputStream(file.inputStream().buffered()).use { input ->
                while (local.size <= MAX_ENTRIES) local += (input.nextEntry ?: break).name
            }
            require(local.size == names.size && local.toSet() == names) { "local headers differ" }
        }
        val expected = json.decodeFromString<Manifest>(utf8(requireNotNull(manifest)))
        require(expected.schema == MANIFEST_SCHEMA && expected.entries == digests) { "manifest mismatch" }
        val notes = json.decodeFromString<Document>(utf8(requireNotNull(document)))
        require(notes.schema == SCHEMA && SHA.matches(notes.paperSha256))
        require(notes.space.isNotBlank() && !notes.space.trim().equals("health", ignoreCase = true))
        require(SLUG.matches(notes.topic))
        if (notes.paperSha256 != docSha256) throw NotesRefused("这些批注属于另一篇文档，未导入")
        val ids = HashSet<String>()
        // A clock that ran ahead must not outrank every later export.
        val exportedAt = notes.exportedAt.coerceIn(0, System.currentTimeMillis())
        return NotesBundle(exportedAt, notes.notes.orEmpty().map { item ->
            require(ID.matches(item.id) && ids.add(item.id))
            require(item.page in 0 until pageCount) { "page" }
            require(BLOCK.matches(item.blockId) && item.box.size == 4)
            // Region rejects empty and out-of-page boxes.
            val region = Region(item.box[0], item.box[1], item.box[2], item.box[3])
            val picture = if (item.crop.isEmpty()) null else requireNotNull(pictures[item.crop])
            ArchivedNote(item.id, item.page, item.blockId, item.column, region, item.excerpt, item.comment, picture)
        })
    }

    private fun utf8(data: ByteArray) = data.decodeToString(throwOnInvalidSequence = true)

    /**
     * The oldest complete copy in [directory] that no running delivery owns: what a failed
     * write-back, or a process that died while writing, has left behind.
     */
    fun rescued(directory: File): File? = directory.absoluteFile.listFiles().orEmpty()
        .filter { it.name.startsWith(BACKUP) && it.name.endsWith(".tmp") }
        .filter { it.absolutePath !in inFlight && it.length() > 0 }
        .minByOrNull { it.lastModified() }

    /**
     * Hands a finished [archive] to the chosen document. A provider cannot rename into place, so
     * the earlier content is kept aside in [scratch] and written back if the copy fails. Nothing is
     * written unless that content could be read or the document is verifiably empty, and the copy
     * outlives a failed write-back.
     */
    fun deliver(resolver: ContentResolver, archive: File, destination: Uri, scratch: File) {
        if (destination.scheme == "file") {
            val target = File(requireNotNull(destination.path))
            val temp = File.createTempFile(".notes-", ".tmp", target.absoluteFile.parentFile)
            try {
                archive.copyTo(temp, overwrite = true)
                Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
            return
        }
        // One writer per document, or a second would back up the first one's half-written output.
        synchronized(destinations.computeIfAbsent(destination.toString()) { Any() }) {
            replace(resolver, archive, destination, scratch.absoluteFile)
        }
    }

    private fun replace(resolver: ContentResolver, archive: File, destination: Uri, scratch: File) {
        // Fail before the destination is truncated if there is nothing to write.
        if (!archive.isFile) throw IOException("批注包不存在")
        val backup = keepAside(resolver, destination, scratch)
        var keep = false
        try {
            fun put(source: File) {
                val out = resolver.openOutputStream(destination, "wt") ?: throw IOException("无法写入")
                out.use { source.inputStream().use { input -> input.copyTo(it) } }
            }
            try {
                put(archive)
            } catch (failure: Throwable) {
                if (backup != null) try {
                    put(backup)
                } catch (again: Throwable) {
                    failure.addSuppressed(again)
                    if (!holds(resolver, destination, backup)) {
                        keep = true
                        throw NotesNotRestored(backup, failure)
                    }
                }
                throw failure
            }
        } finally {
            if (backup != null) {
                if (!keep) backup.delete()
                inFlight.remove(backup.absolutePath)
            }
        }
    }

    /**
     * Copies what the document holds into [scratch], or returns null if it holds nothing. The copy
     * takes its backup name only once complete, and is in flight from the moment it has that name.
     */
    private fun keepAside(resolver: ContentResolver, destination: Uri, scratch: File): File? {
        val partial = File.createTempFile(PARTIAL, ".part", scratch)
        try {
            val length = try {
                val input = resolver.openInputStream(destination) ?: throw IOException("无法读取")
                input.use { from ->
                    FileOutputStream(partial).use { to -> from.copyTo(to).also { to.fd.sync() } }
                }
            } catch (_: Exception) {
                if (isEmpty(resolver, destination)) return null
                throw NotesRefused("无法读取所选文件的原内容，未做改动。请另选文件名导出")
            }
            if (length == 0L) return null
            val backup = File(scratch, BACKUP + partial.name.removePrefix(PARTIAL).removeSuffix(".part") + ".tmp")
            inFlight.add(backup.absolutePath)
            try {
                Files.move(partial.toPath(), backup.toPath(), ATOMIC_MOVE)
            } catch (failure: IOException) {
                inFlight.remove(backup.absolutePath)
                throw failure
            }
            return backup
        } finally {
            partial.delete()
        }
    }

    /** True only if the provider states a size, and every size it states is zero. */
    private fun isEmpty(resolver: ContentResolver, destination: Uri): Boolean {
        val listed = try {
            resolver.query(destination, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                val column = it.getColumnIndex(OpenableColumns.SIZE)
                if (column >= 0 && it.moveToFirst() && !it.isNull(column)) it.getLong(column) else null
            }
        } catch (_: Exception) {
            null
        }
        val stat = try {
            resolver.openFileDescriptor(destination, "r")?.use { it.statSize }?.takeIf { it >= 0 }
        } catch (_: Exception) {
            null
        }
        val sizes = listOfNotNull(listed, stat)
        return sizes.isNotEmpty() && sizes.all { it == 0L }
    }

    private fun holds(resolver: ContentResolver, destination: Uri, expected: File) = try {
        resolver.openInputStream(destination)?.use { it.readBytes().contentEquals(expected.readBytes()) } == true
    } catch (_: Exception) {
        false
    }
}
