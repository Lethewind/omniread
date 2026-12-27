package dev.lethewind.omniread.comic

import android.graphics.Bitmap
import android.graphics.Color
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BubbleCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = "a".repeat(64)

    @Test fun freshCropHitsAfterReopeningOnlyInTheSameBookAndModel() {
        val directory = File(temp.root, "first")
        val cache = BubbleCache(directory)
        val crop = comicPage().crop(sampleBox)
        assertEquals(Color.BLACK, crop.getPixel(150, 140))
        val original = cache.key(crop, "vision-a")
        val translation = "谢谢你！\n明天见。"
        cache.put(original, translation)

        val reopened = BubbleCache(directory)
        val page = comicPage()
        page.setPixel(0, 0, Color.RED)
        val fresh = page.crop(sampleBox)
        assertEquals(translation, reopened.get(reopened.key(fresh, "vision-a")))
        assertNull(reopened.get(reopened.key(fresh, "vision-b")))
        assertNull(BubbleCache(temp.newFolder()).get(original))

        page.setPixel(399, 419, Color.RED)
        val changed = reopened.key(page.crop(sampleBox), "vision-a")
        assertNotEquals(original, changed)
        assertNull(reopened.get(changed))
        reopened.put(original, "新译文")
        assertEquals("新译文", cache.get(original))
    }

    @Test fun digestIncludesShapeEvenWithTheSamePixelSequence() {
        val cache = BubbleCache(temp.root)
        val pixels = intArrayOf(Color.BLACK, Color.WHITE)
        val wide = Bitmap.createBitmap(pixels, 2, 1, Bitmap.Config.ARGB_8888)
        val tall = Bitmap.createBitmap(pixels, 1, 2, Bitmap.Config.ARGB_8888)
        val scope = "vision/测试"
        val digest = cache.key(wide, scope)
        assertEquals("1321acfefb7a18d767b49ff6ae1f5ae7857f7648a56559b977be41f92b67fa62", digest)
        assertNotEquals(digest, cache.key(tall, scope))
        wide.recycle()
        val invalid = cache.key(wide, scope)
        cache.put(invalid, "失效的裁片")
        assertNull(cache.get(invalid))
    }

    @Test fun brokenOrMisplacedRecordsMissAndCanBeReplaced() {
        val cache = BubbleCache(temp.root)
        cache.put(key, "hello")
        val entry = temp.root.listFiles()!!.single()
        val record = entry.readBytes()
        val other = "b".repeat(64)
        entry.copyTo(File(temp.root, other))
        assertNull(cache.get(other))
        entry.writeBytes(record.copyOf(record.size - 1))
        assertNull(cache.get(key))
        entry.writeBytes(record + byteArrayOf(0))
        assertNull(cache.get(key))
        record[4] = 'H'.code.toByte()
        entry.writeBytes(record)
        assertNull(cache.get(key))
        entry.writeBytes(byteArrayOf(127, -1, -1, -1))
        assertNull(cache.get(key))
        cache.put(key, "恢复")
        assertEquals("恢复", BubbleCache(temp.root).get(key))
    }

    @Test fun blanksAndOversizedUtf8DoNotReplaceAnExistingAnswer() {
        val cache = BubbleCache(temp.root)
        val limit = "译".repeat(1365) + "!"
        cache.put(key, limit)
        cache.put(key, " \n\t")
        cache.put(key, limit + "!")
        assertEquals(limit, cache.get(key))
    }

    @Test fun invalidKeysAndSymbolicLinksCannotReachAnotherBook() {
        val directory = temp.newFolder("first")
        val sibling = temp.newFolder("second")
        val cache = BubbleCache(directory)
        val other = BubbleCache(sibling)
        other.put(key, "另一本书")
        val traversal = "../second/$key"
        cache.put(traversal, "越界")
        assertNull(cache.get(traversal))
        Files.createSymbolicLink(File(directory, key).toPath(), File(sibling, key).toPath())
        assertNull(cache.get(key))
        cache.put(key, "这本书")
        assertEquals("另一本书", other.get(key))
        assertEquals("这本书", cache.get(key))
    }

    @Test fun unavailableDirectoryAndFailedReplacementLeaveNoPartialRecord() {
        val blocked = BubbleCache(temp.newFile())
        blocked.put(key, "无法写入")
        assertNull(blocked.get(key))
        val directory = temp.newFolder()
        val conflict = File(directory, key)
        assertTrue(conflict.mkdir())
        val cache = BubbleCache(directory)
        cache.put(key, "无法替换")
        assertNull(cache.get(key))
        assertEquals(conflict, directory.listFiles()!!.single())
    }

    @Test fun writersShareTheEntryLimitAndEvictTheOldestTranslationOnly() {
        val directory = temp.newFolder()
        val first = BubbleCache(directory)
        val second = BubbleCache(directory)
        first.put(key, "最早")
        assertTrue(File(directory, key).setLastModified(1000L))
        val unrelated = File(directory, "title.txt").apply { writeText("书名") }
        repeat(160) { index ->
            val writer = if (index % 2 == 0) first else second
            writer.put(index.toString(16).padStart(64, '0'), "译文 $index")
        }
        assertNull(first.get(key))
        assertEquals("译文 159", first.get(159.toString(16).padStart(64, '0')))
        assertEquals(160, directory.listFiles()!!.count { it != unrelated })
        assertEquals("书名", unrelated.readText())
    }
}
