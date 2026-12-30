package dev.lethewind.omniread.omnipack

import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

internal object Sample {
    val bytes: ByteArray by lazy {
        checkNotNull(Sample::class.java.getResourceAsStream("/omnipack/paper.omnipack")).use { it.readBytes() }
    }
    private val entries: Map<String, ByteArray> by lazy {
        ZipInputStream(bytes.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes() }
        }
    }
    val pdf get() = entries.getValue(OmniPack.PDF)
    val layout get() = entries.getValue(OmniPack.LAYOUT)
    val brief get() = entries.getValue(OmniPack.BRIEF)
    val id get() = sha(pdf)
}

/** STORED unless a name is listed in [deflated]. */
internal fun zip(entries: List<Pair<String, ByteArray>>, deflated: Set<String> = emptySet(), comment: String? = null): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        comment?.let(zip::setComment)
        for ((name, data) in entries) {
            zip.putNextEntry(ZipEntry(name).apply {
                if (name !in deflated) {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    compressedSize = size
                    crc = CRC32().apply { update(data) }.value
                }
            })
            zip.write(data)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

internal fun manifest(sizes: Map<String, Pair<String, Long>>) = sizes.entries.joinToString(
    ",", "{\"schema_version\":\"omnipaper.manifest.v1\",\"entries\":{", "}}",
) { (name, value) -> "\"$name\":{\"sha256\":\"${value.first}\",\"bytes\":${value.second}}" }.toByteArray()

internal fun packEntries(
    pdf: ByteArray = Sample.pdf, layout: ByteArray = Sample.layout, brief: ByteArray = Sample.brief,
): List<Pair<String, ByteArray>> {
    val files = listOf(OmniPack.PDF to pdf, OmniPack.LAYOUT to layout, OmniPack.BRIEF to brief)
    return files + (OmniPack.MANIFEST to manifest(files.associate { it.first to (sha(it.second) to it.second.size.toLong()) }))
}

internal fun pack(pdf: ByteArray = Sample.pdf, layout: ByteArray = Sample.layout, brief: ByteArray = Sample.brief) =
    zip(packEntries(pdf, layout, brief))

/** Replaces the [occurrence]th appearance of [from] with the equally long [to]. */
internal fun ByteArray.patch(from: String, to: String, occurrence: Int = 0): ByteArray {
    require(from.length == to.length)
    val needle = from.toByteArray()
    var seen = 0
    for (at in 0..size - needle.size) {
        if (needle.indices.all { this[at + it] == needle[it] } && seen++ == occurrence) {
            return copyOf().also { to.toByteArray().copyInto(it, at) }
        }
    }
    error("$from not found")
}

/** Every way the container, manifest or PDF can be unacceptable. */
internal fun hostilePacks(): Map<String, ByteArray> {
    val base = packEntries()
    fun renamed(name: String) = zip(base.map { if (it.first == OmniPack.BRIEF) name to it.second else it })
    val flipped = Sample.pdf.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
    return mapOf(
        "extra_parent" to zip(base + ("../x" to byteArrayOf(1))),
        "traversal" to renamed("../memory-brief.json"),
        "absolute" to renamed("/memory-brief.json"),
        "backslash" to renamed("a\\memory-brief.json"),
        "extra_entry" to zip(base + ("extra.txt" to byteArrayOf(1))),
        "duplicate" to renamed("layout-ast.jsoX").patch("layout-ast.jsoX", "layout-ast.json")
            .patch("layout-ast.jsoX", "layout-ast.json"),
        "deflated" to zip(base, deflated = setOf(OmniPack.LAYOUT)),
        "local_name" to zip(base).patch("memory-brief.json", "memory-brieF.json"),
        "prefix" to "#!prefix\n".toByteArray() + zip(base),
        "comment" to zip(base, comment = "hello"),
        "truncated" to zip(base).let { it.copyOf(it.size - 100) },
        "trailing" to zip(base) + byteArrayOf(0),
        "pdf_hash" to zip(base.map { if (it.first == OmniPack.PDF) it.first to flipped else it }),
        "manifest" to zip(base.map { if (it.first == OmniPack.MANIFEST) it.first to "{".toByteArray() else it }),
    )
}

private fun f6(value: Float) = BigDecimal(value.toDouble()).setScale(6, RoundingMode.HALF_EVEN).toPlainString()

internal data class TestBlock(
    val type: String, val column: Int, val x0: Float, val y0: Float, val x1: Float, val y1: Float, val text: String,
)

/** A one-document layout for [pdf]; pages beyond those given stay empty. */
internal fun layoutJson(pdf: ByteArray, docSha: String = sha(pdf), pages: List<List<TestBlock>>): ByteArray =
    pages.withIndex().joinToString(",", "{\"schema_version\":\"omnipaper.layout-ast.v1\",\"doc_sha256\":\"$docSha\"," +
        "\"engine\":\"test\",\"page_count\":${pages.size},\"pages\":[", "]}") { (page, blocks) ->
        "{\"page_index\":$page,\"width_pt\":612,\"height_pt\":792,\"column_count\":2,\"blocks\":[" +
            blocks.withIndex().joinToString(",") { (order, b) ->
                val box = listOf(b.x0, b.y0, b.x1, b.y1)
                val hash = sha("$page|${b.type}|${box.joinToString(",", transform = ::f6)}|${b.text}".toByteArray())
                "{\"block_id\":\"p${page}_b$order\",\"reading_order\":$order,\"block_type\":\"${b.type}\"," +
                    "\"column_id\":${b.column},\"bbox_pt\":[0,0,1,1],\"bbox_norm\":${box.joinToString(",", "[", "]")}," +
                    "\"text\":\"${b.text}\",\"lines\":[],\"sha256\":\"$hash\"}"
            } + "]}"
    }.toByteArray()

/** Writes a valid pack with a PDF payload of [payload] bytes without ever holding it in memory. */
internal fun largePack(file: File, payload: Long): String {
    val head = "%PDF-1.4\n".toByteArray()
    val chunk = ByteArray(1 shl 16) { (it * 31).toByte() }
    fun body(write: (ByteArray, Int) -> Unit) {
        write(head, head.size)
        var left = payload - head.size
        while (left > 0) {
            val count = minOf(left, chunk.size.toLong()).toInt()
            write(chunk, count)
            left -= count
        }
    }
    val digest = MessageDigest.getInstance("SHA-256")
    val crc = CRC32()
    body { data, count -> digest.update(data, 0, count); crc.update(data, 0, count) }
    val id = digest.digest().joinToString("") { "%02x".format(it) }
    val layout = layoutJson(ByteArray(0), id, listOf(listOf(TestBlock("paragraph", 0, .1f, .1f, .9f, .2f, "large payload"))))
    val brief = String(Sample.brief).replace(Sample.id, id).toByteArray()
    val sidecars = listOf(OmniPack.LAYOUT to layout, OmniPack.BRIEF to brief)
    val listing = manifest(mapOf(OmniPack.PDF to (id to payload)) +
        sidecars.associate { it.first to (sha(it.second) to it.second.size.toLong()) })
    ZipOutputStream(file.outputStream().buffered()).use { zip ->
        fun stored(name: String, bytes: Long, checksum: Long) = zip.putNextEntry(ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes
            compressedSize = bytes
            this.crc = checksum
        })
        stored(OmniPack.PDF, payload, crc.value)
        body { data, count -> zip.write(data, 0, count) }
        for ((name, data) in sidecars + (OmniPack.MANIFEST to listing)) {
            stored(name, data.size.toLong(), CRC32().apply { update(data) }.value)
            zip.write(data)
        }
    }
    return id
}
