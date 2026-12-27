package dev.lethewind.omniread.panels

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.descendants
import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.dp
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class PinPanelsTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var overlay: FrameLayout
    private lateinit var panels: PinPanels
    private val cards get() = overlay.descendants.filterIsInstance<PinCard>().toList()

    @Before
    fun setUp() {
        overlay = FrameLayout(RuntimeEnvironment.getApplication())
        panels = PinPanels(overlay)
    }

    @After
    fun tearDown() = panels.close()

    private fun layout(width: Int = 1120, height: Int = 640) {
        val w = overlay.context.dp(width)
        val h = overlay.context.dp(height)
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, w, h)
    }

    private fun show(vararg pins: Pin) {
        panels.show(folder.root, pins.toList(), {}, {}, {})
        layout()
    }

    private fun PinCard.text(label: String) =
        descendants.filterIsInstance<TextView>().single { it.text == label || it.contentDescription == label }

    private fun touch(action: Int, x: Int, y: Int): Boolean {
        val event = MotionEvent.obtain(0, 0, action, x.toFloat(), y.toFloat(), 0)
        return try {
            overlay.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun drag(x: Int, y: Int, dx: Int, dy: Int) {
        assertTrue(touch(MotionEvent.ACTION_DOWN, x, y))
        assertTrue(touch(MotionEvent.ACTION_MOVE, x + dx, y + dy))
        assertTrue(touch(MotionEvent.ACTION_UP, x + dx, y + dy))
        layout()
    }

    private fun checkInside() {
        val viewport = Rect(0, 0, overlay.width, overlay.height)
        for (card in cards) {
            val bounds = Rect().also(card::getHitRect)
            assertTrue("$bounds in $viewport", viewport.contains(bounds))
        }
    }

    @Test
    fun layoutWrapsBothRailsWithoutOverlapAndPassesThroughEmptySpace() {
        show(pin(0), pin(1, false), pin(2), pin(3, false), pin(4))
        assertEquals(4, cards.size)
        assertTrue(cards[0].right < overlay.width / 2)
        assertTrue(cards[1].left > overlay.width / 2)
        assertFalse(touch(MotionEvent.ACTION_DOWN, overlay.width / 2, overlay.height / 2))
        for (leftCount in 0..4) {
            show(*Array(4) { pin(it, it < leftCount) })
            for ((w, h) in listOf(1120 to 640, 480 to 760, 800 to 380)) {
                layout(w, h)
                checkInside()
                val boxes = cards.map { Rect().also(it::getHitRect) }
                boxes.forEachIndexed { index, box ->
                    assertTrue(boxes.take(index).none { Rect.intersects(box, it) })
                }
            }
        }
    }

    @Test
    fun dragResizeAndRefreshPreserveBoundsUntilThePinChangesSides() {
        show(pin(0), pin(1, false))
        val card = cards.first()
        val x = card.left
        val y = card.top
        drag(x + 10, y + 10, 80, 40)
        assertSame(card, cards.last())
        assertEquals(x + 80, card.left)
        assertEquals(y + 40, card.top)

        val width = card.width
        val height = card.height
        val inset = overlay.context.dp(20)
        drag(card.right - inset, card.bottom - inset, 60, 50)
        assertEquals(width + 60, card.width)
        assertEquals(height + 50, card.height)
        show(pin(1, false), pin(0))
        assertEquals(x + 80, card.left)
        assertEquals(width + 60, card.width)

        drag(card.left + 10, card.top + 10, -overlay.width, overlay.height)
        assertEquals(0, card.left)
        assertEquals(overlay.height, card.bottom)
        layout(240, 180)
        checkInside()
        show(pin(0, false))
        assertSame(card, cards.single())
        assertTrue(card.left > overlay.width / 2)
        drag(card.right - inset, card.bottom - inset, overlay.width, overlay.height)
        checkInside()
    }

    @Test
    fun callbacksFollowTheLatestPinAndRemovedViewsAreInert() {
        val unrelated = View(overlay.context)
        overlay.addView(unrelated)
        show(pin(0), pin(1, false))
        val card = cards.first()
        val refreshed = pin(0).copy(page = 41)
        val calls = mutableListOf<Pair<String, Pin>>()
        panels.show(
            folder.root, listOf(refreshed, pin(1, false)),
            jump = { calls += "jump" to it },
            dismiss = { calls += "dismiss" to it },
            select = { calls += "select" to it },
        )
        assertSame(card, cards.first())
        card.text("第 42 页")
        card.text("回跳").performClick()
        card.text("伴读").performClick()
        card.text("收纳").performClick()
        assertEquals(1, cards.size)
        card.text("回跳").performClick()
        assertEquals(listOf("jump", "select", "dismiss").map { it to refreshed }, calls)

        show()
        assertEquals(1, overlay.childCount)
        show(pin(2))
        panels.close()
        assertEquals(1, overlay.childCount)
        assertSame(unrelated, overlay.getChildAt(0))
    }

    private fun awaitMain(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            assertTrue("Timed out waiting for preview", System.nanoTime() < deadline)
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun previewLoadsFromBookDirectoryAndReleasesOnReplacementAndClose() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            controller.get().setContentView(overlay)
            val source = pin(0)
            val book = folder.newFolder("book")
            File(book, source.image).outputStream().use {
                Bitmap.createBitmap(3072, 512, Bitmap.Config.ARGB_8888)
                    .compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            panels.show(book, listOf(source), {}, {}, {})
            val card = cards.single()
            val image = card.descendants.filterIsInstance<ImageView>().single()
            awaitMain { image.drawable != null }
            val bitmap = (image.drawable as BitmapDrawable).bitmap
            assertEquals(1536, bitmap.width)
            assertEquals(256, bitmap.height)
            fun scale() = FloatArray(9).also(image.imageMatrix::getValues)[0]
            val fitted = scale()
            card.text("缩放").performClick()
            assertTrue(scale() > fitted)
            repeat(2) { card.text("缩放").performClick() }
            assertEquals(fitted, scale(), .001f)

            val other = folder.newFolder("other")
            panels.show(other, listOf(source.copy(image = "../book/${source.image}")), {}, {}, {})
            assertNull(image.drawable)
            awaitMain { card.descendants.filterIsInstance<TextView>().any { it.text == "摘图不可用" } }
            panels.show(book, listOf(source), {}, {}, {})
            awaitMain { image.drawable != null }
            panels.close()
            assertNull(image.drawable)
            assertTrue(cards.isEmpty())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
