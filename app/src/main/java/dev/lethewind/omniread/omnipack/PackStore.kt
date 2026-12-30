package dev.lethewind.omniread.omnipack

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** A pack that was not imported. [message] is shown to the reader as it is. */
internal class PackRefused(val code: String, message: String) : IOException(message)

internal data class Sidecars(val layout: OmniPack.Layout? = null, val brief: OmniPack.Brief? = null)

/**
 * Accepted sidecars live in a generation directory beside book.pdf. One small pointer file names
 * the current generation and is replaced atomically, so a reader sees either the old pair or the new.
 */
internal object PackStore {
    private const val POINTER = "omnipack.current"
    private const val PREFIX = "omnipack-"
    private val names = listOf(OmniPack.LAYOUT, OmniPack.BRIEF)

    fun refusal(code: String): PackRefused {
        val reason = when (code) {
            "too_large" -> "内容超出大小限制"
            "manifest" -> "清单无法解析"
            "pdf" -> "论文 PDF 缺损或与清单不符"
            else -> "压缩包结构不合格"
        }
        return PackRefused(code, "无法导入 OmniPack：$reason（$code）")
    }

    fun notice(problems: List<String>): String {
        val parts = listOfNotNull(
            "版面结构".takeIf { problems.any { it.startsWith("layout") } },
            "知识简报".takeIf { problems.any { it.startsWith("brief") } },
        )
        return "已导入 PDF，但${parts.joinToString("和")}未通过校验，未采用"
    }

    fun current(book: File): File? = try {
        File(book, POINTER).readText().takeIf { it.startsWith(PREFIX) && File(it).name == it }
            ?.let { File(book, it) }?.takeIf { it.isDirectory }
    } catch (_: IOException) {
        null
    }

    /** Copies the accepted entries of a verified [container] into the staged [book] directory. */
    fun stage(container: File, pack: OmniPack.Pack, book: File) {
        val accepted = listOfNotNull(
            OmniPack.LAYOUT.takeIf { pack.layout != null }, OmniPack.BRIEF.takeIf { pack.brief != null },
        )
        if (accepted.isEmpty()) return
        publish(book) { generation ->
            for (name in accepted) synced(File(generation, name)) { OmniPack.copyEntry(container, name, it) }
        }
    }

    /**
     * Attaches the sidecars staged in [from] to the stored book in [to]. A sidecar the new pack did
     * not deliver intact keeps its earlier copy: both describe the same PDF. Study data is elsewhere.
     */
    fun adopt(from: File, to: File) {
        val next = current(from) ?: return
        val previous = current(to)
        publish(to) { generation ->
            for (name in names) {
                val source = File(next, name).takeIf { it.isFile }
                    ?: previous?.let { File(it, name) }?.takeIf { it.isFile } ?: continue
                synced(File(generation, name)) { out -> source.inputStream().use { it.copyTo(out) } }
            }
        }
    }

    /** Each sidecar is verified again; one that no longer passes is left unused. */
    fun load(book: File, docSha256: String): Sidecars {
        val generation = current(book) ?: return Sidecars()
        fun <T> read(name: String, parse: (File) -> T): T? = try {
            File(generation, name).takeIf { it.isFile }?.let(parse)
        } catch (_: Exception) {
            null
        }
        return Sidecars(
            read(OmniPack.LAYOUT) { OmniPack.readLayout(it, docSha256) },
            read(OmniPack.BRIEF) { OmniPack.readBrief(it, docSha256) },
        )
    }

    private fun synced(file: File, write: (FileOutputStream) -> Unit) = FileOutputStream(file).use {
        write(it)
        it.fd.sync()
    }

    private fun publish(book: File, fill: (File) -> Unit) {
        val generation = File(book, PREFIX + UUID.randomUUID())
        val pointer = File(book, "$POINTER.tmp")
        var published = false
        try {
            if (!generation.mkdir()) throw IOException("无法保存 OmniPack 内容")
            fill(generation)
            synced(pointer) { it.write(generation.name.toByteArray()) }
            Files.move(pointer.toPath(), File(book, POINTER).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            published = true
        } finally {
            if (!published) {
                generation.deleteRecursively()
                pointer.delete()
            }
        }
        book.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith(PREFIX) && it.name != generation.name }
            .forEach { it.deleteRecursively() }
    }
}
