package dev.lethewind.omniread.library

import dev.lethewind.omniread.Damage
import dev.lethewind.omniread.Kind
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DamagedBooksTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = File(temp.root, "library")
    private val store by lazy { BookStore(root) }
    private val comic by lazy { archive("1.png" to image(40), "2.png" to image(50)) }

    private fun add(title: String, data: ByteArray) = store.importBooks { add(title) { it.write(data) } }.single()
    private fun list() = store.books { throw FileNotFoundException() }

    @Test fun brokenCopiesStayListedBesideIntactOnes() {
        val intact = add("完好", image(30))
        val missing = add("缺失", comic)
        val empty = add("清空", archive("a.png" to image(20)))
        assertTrue(missing.file.delete())
        empty.file.writeBytes(byteArrayOf())
        val books = list().associateBy { it.id }
        assertEquals(3, books.size)
        assertEquals(intact, books[intact.id])
        assertEquals(Damage.MISSING, books[missing.id]!!.damage)
        assertEquals("缺失" to Kind.COMIC, books[missing.id]!!.let { it.title to it.kind })
        assertEquals(Damage.CORRUPT, books[empty.id]!!.damage)
    }

    @Test fun aLostTitleDoesNotHideTheBook() {
        val book = add("书", comic)
        File(book.file.parentFile, "title.txt").delete()
        val listed = list().single()
        assertEquals("未命名图书", listed.title)
        assertNull(listed.damage)
    }

    @Test fun inspectionFindsAChangedByteBehindAnIntactHeader() {
        val book = add("书", comic)
        assertNull(store.inspect(book))
        book.file.writeBytes(comic.copyOf().also { it[60] = (it[60].toInt() xor 1).toByte() })
        assertNull("the listing looks at the header only", list().single().damage)
        assertEquals(Damage.CORRUPT, store.inspect(book))
        book.file.delete()
        assertEquals(Damage.MISSING, store.inspect(book))
    }

    @Test fun removingABrokenBookLeavesTheOthersAndUnknownFolders() {
        val intact = add("完好", image(30))
        val broken = add("损坏", comic)
        broken.file.delete()
        val foreign = File(root, "other").apply { mkdirs() }
        store.remove(list().single { it.id == broken.id })
        assertFalse(broken.file.parentFile!!.exists())
        assertEquals(listOf(intact), list())
        assertTrue(intact.file.isFile && foreign.isDirectory)
        assertThrows(IllegalArgumentException::class.java) { store.remove(broken.copy(id = intact.id)) }
        assertTrue(intact.file.isFile)
    }

    @Test fun importingTheSameFileAgainRepairsTheCopyUnderTheSameId() {
        val book = add("书", comic)
        for (harm in listOf<() -> Unit>(
            { book.file.delete() },
            { book.file.writeBytes(comic.copyOf().also { it[60] = (it[60].toInt() xor 1).toByte() }) },
        )) {
            harm()
            val repaired = add("书", comic)
            assertEquals(book, repaired)
            assertTrue(repaired.file.readBytes().contentEquals(comic))
            assertEquals(listOf(book), list())
            assertEquals(listOf(book.id), root.list().orEmpty().toList())
        }
    }

    @Test fun aSampleThatCannotBeWrittenDoesNotCloseTheShelf() {
        val mine = add("我的", image(30))
        val books = store.books { object : java.io.InputStream() { override fun read(): Int = throw IOException("disk") } }
        assertEquals(listOf(mine), books)
    }

    @Test fun aBrokenSampleIsRestored() {
        val assets = mapOf("samples/comic.cbz" to archive("p.png" to image(40)), "samples/paper.pdf" to pdf())
        val sample = store.books { assets.getValue(it).inputStream() }.first { it.kind == Kind.COMIC }
        sample.file.delete()
        val again = store.books { assets.getValue(it).inputStream() }
        assertEquals(sample, again.single { it.id == sample.id })
        assertTrue(sample.file.isFile)
    }
}
