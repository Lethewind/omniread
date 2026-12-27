package dev.lethewind.omniread

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.GridView
import android.widget.TextView
import androidx.core.view.descendants
import dev.lethewind.omniread.library.pdf
import dev.lethewind.omniread.study.StudyReader
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class CompatLauncherTest {
    @get:Rule val folder = TemporaryFolder()

    @Test @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun activityConsumesComicVolumeBeforeAViewOutsideTheDesk() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val desk = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ReadingDesk
            fun await(condition: () -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                while (!condition()) {
                    shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.MILLISECONDS)
                    check(System.nanoTime() < deadline)
                    Thread.sleep(10)
                }
            }
            val grid = desk.descendants.filterIsInstance<GridView>().first()
            await { grid.childCount == 2 }
            val index = (0 until grid.count).first { (grid.adapter.getItem(it) as Book).kind == Kind.COMIC }
            val book = grid.adapter.getItem(index) as Book
            val store = ReadingStore.shared(activity)
            assertTrue(grid.performItemClick(grid.getChildAt(index), index, index.toLong()))
            await { store.state.reading(book.id).total == 5 }
            val outside = TextView(activity).apply {
                isFocusableInTouchMode = true
                setOnKeyListener { _, _, _ -> error("Volume key fell through to the focused view") }
            }
            activity.addContentView(outside, ViewGroup.LayoutParams(1, 1))
            assertTrue(outside.requestFocus())
            fun press(code: Int, page: Int) {
                val decor = activity.window.decorView
                assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
                assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
                await { store.state.reading(book.id).page == page }
            }
            press(KeyEvent.KEYCODE_VOLUME_DOWN, 1)
            press(KeyEvent.KEYCODE_VOLUME_UP, 0)
            activity.setContentView(TextView(activity))
            assertSame(activity, activity.window.callback)
        }
    }

    @Test @Config(shadows = [SamplePdfShadow::class, SamplePageShadow::class])
    fun opensFileFromActualLauncherOnAndroid12L() {
        val file = folder.newFile("read.pdf").apply { writeBytes(pdf()) }
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.fromFile(file), "application/pdf")
        Robolectric.buildActivity(MainActivity::class.java, intent).setup().use { controller ->
            val activity = controller.get()
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (content.descendants.none { it is StudyReader }) {
                shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.MILLISECONDS)
                check(System.nanoTime() < deadline)
                Thread.sleep(10)
            }
            assertEquals(32, Build.VERSION.SDK_INT)
            assertTrue(file.exists())
        }
    }

    @Test fun launchesOnAndroid12LWithoutSpatialRuntime() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            assertEquals(32, Build.VERSION.SDK_INT)
            assertEquals("dev.lethewind.omniread.compat3d", activity.packageName)
            val container = activity.findViewById<ViewGroup>(android.R.id.content)
            assertTrue(container.getChildAt(0) is ReadingDesk)
        }
    }
}

@Config(sdk = [32])
class CompatReaderKeyDispatchTest : ReaderKeyDispatchTest()
