package dev.lethewind.omniread.comic

import android.graphics.Bitmap
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.zip.CRC32

/** One private directory per book. Call from the reader's IO thread. */
internal class BubbleCache(private val directory: File) {
    private companion object {
        const val MAX_ENTRIES = 160
        const val MAX_BYTES = 4096
        val validKey = Regex("[0-9a-f]{64}")
        val publicationLock = Any()
    }

    // An unreadable crop yields an invalid key so it can never share a cached answer.
    fun key(crop: Bitmap, modelScope: String): String {
        if (crop.isRecycled) return ""
        var copy: Bitmap? = null
        return try {
            if (crop.config == Bitmap.Config.HARDWARE) {
                copy = crop.copy(Bitmap.Config.ARGB_8888, false) ?: return ""
            }
            val image = copy ?: crop
            val digest = MessageDigest.getInstance("SHA-256")
            // Big-endian dimensions fix the number of row-major ARGB bytes before the UTF-8 scope.
            digest.update(ByteBuffer.allocate(8).putInt(image.width).putInt(image.height).array())
            val row = IntArray(image.width)
            val bytes = ByteBuffer.allocate(row.size * Int.SIZE_BYTES)
            val pixels = bytes.asIntBuffer()
            for (y in 0 until image.height) {
                image.getPixels(row, 0, row.size, 0, y, row.size, 1)
                pixels.rewind()
                pixels.put(row)
                digest.update(bytes.array())
            }
            digest.digest(modelScope.encodeToByteArray(throwOnInvalidSequence = true)).toHexString()
        } catch (_: Exception) {
            ""
        } finally {
            copy?.recycle()
        }
    }

    fun get(key: String): String? {
        if (!validKey.matches(key)) return null
        return try {
            val root = directory.toPath()
            val path = root.resolve(key)
            if (Files.isSymbolicLink(root) || !Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
            DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS).buffered()).use { input ->
                val size = input.readInt()
                if (size !in 1..MAX_BYTES) return null
                val data = ByteArray(size)
                input.readFully(data)
                if (input.readInt() != checksum(key, data) || input.read() != -1) return null
                data.decodeToString(throwOnInvalidSequence = true).takeUnless { it.isBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun put(key: String, translation: String) {
        if (!validKey.matches(key) || translation.length !in 1..MAX_BYTES || translation.isBlank()) return
        try {
            val data = translation.encodeToByteArray(throwOnInvalidSequence = true)
            if (data.size > MAX_BYTES) return
            val root = directory.toPath()
            if (Files.isSymbolicLink(root)) return
            Files.createDirectories(root)
            val temp = Files.createTempFile(root, ".bubble-", ".tmp")
            try {
                DataOutputStream(Files.newOutputStream(temp, NOFOLLOW_LINKS).buffered()).use { output ->
                    output.writeInt(data.size)
                    output.write(data)
                    output.writeInt(checksum(key, data))
                }
                // Multiple readers can publish to the same book. Only replacement and eviction need a lock.
                synchronized(publicationLock) {
                    Files.move(temp, root.resolve(key), ATOMIC_MOVE, REPLACE_EXISTING)
                    trim(key)
                }
            } finally {
                Files.deleteIfExists(temp)
            }
        } catch (_: Exception) {
            // A failed write must still let the reader display the translation.
        }
    }

    private fun checksum(key: String, data: ByteArray): Int = CRC32().apply {
        update(key.encodeToByteArray())
        update(data)
    }.value.toInt()

    private fun trim(written: String) {
        val others = directory.listFiles { file ->
            file.name != written && validKey.matches(file.name) && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)
        } ?: return
        if (others.size < MAX_ENTRIES) return
        val oldestFirst = others.map { it to it.lastModified() }.sortedBy { it.second }
        for ((file, _) in oldestFirst.take(others.size - MAX_ENTRIES + 1)) file.delete()
    }
}
