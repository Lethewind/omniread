package dev.lethewind.omniread.panels

import android.app.Activity
import android.os.Looper
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.descendants
import java.io.File
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class WindowPanelsTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup()
    private val overlay = FrameLayout(activity.get())
    private val opened = mutableListOf<Pair<String, String>>()
    private val closed = mutableListOf<Pair<String, String>>()
    private var failAt: String? = null
    private val windows = List(4) { index ->
        PinWindow(
            id = "child-$index",
            launch = { _, id, tag ->
                if (id == failAt) throw IllegalStateException()
                opened += id to tag
            },
            dismiss = { _, id, tag -> closed += id to tag },
        )
    }
    private val panels = PanelSet(WindowPanels(overlay, windows)::render)
    private val pins = listOf(pin(0), pin(1, false), pin(2), pin(3, false))

    @Before
    fun attach() = activity.get().setContentView(overlay)

    @After
    fun tearDown() {
        panels.close()
        activity.pause().stop().destroy()
    }

    @Test
    fun fourIndependentLaunchesRefreshInPlaceAndCloseByTag() {
        panels.show(File("."), pins, {}, {}, {})
        assertEquals(listOf("child-0", "child-3", "child-1", "child-2"), opened.map { it.first })
        val cards = windows.map { window ->
            PinCard(overlay.context).also { window.attach(checkNotNull(window.current).tag, it) }
        }
        val selected = mutableListOf<Int>()
        panels.show(File("."), pins, {}, {}, { selected += it.page })
        assertEquals(4, opened.size)
        cards[3].descendants.filterIsInstance<TextView>().single { it.contentDescription == "伴读" }.performClick()
        assertEquals(listOf(1), selected)
        cards[2].descendants.filterIsInstance<TextView>().single { it.contentDescription == "收纳" }.performClick()
        assertEquals(listOf(opened.last()), closed)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertEquals(0, overlay.childCount)
        panels.close()
        assertEquals(opened.toSet(), closed.toSet())
        assertTrue(windows.all { it.current == null })
    }

    @Test
    fun lateAttachReleaseAndCloseFromPreviousReaderCannotStealReusedSlot() {
        panels.show(File("."), pins.take(1), {}, {}, {})
        val old = opened.single()
        val next = PanelSet(WindowPanels(overlay, windows)::render)
        next.show(File("."), listOf(pin(7)), {}, {}, {})
        val window = windows.first()
        val card = PinCard(overlay.context)
        window.attach(opened.last().second, card)
        val stale = PinCard(overlay.context)
        window.attach(old.second, stale)
        window.release(stale)
        panels.close()
        assertTrue(closed.all { it == old })
        assertSame(card, window.current?.card)
        assertEquals(7, window.current?.item?.pin?.page)
        next.close()
        assertEquals(opened.last(), closed.last())
    }

    @Test
    fun releasedViewCanReattachOrReturnToTheCanvasForDismissal() {
        val dismissed = mutableListOf<Int>()
        panels.show(File("."), pins, {}, { dismissed += it.page }, {})
        val cards = windows.map { window ->
            PinCard(overlay.context).also { window.attach(checkNotNull(window.current).tag, it) }
        }
        val window = windows.first()
        val tag = checkNotNull(window.current).tag
        window.release(cards.first())
        val replacement = PinCard(overlay.context)
        window.attach(tag, replacement)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertSame(replacement, window.current?.card)
        assertEquals(0, overlay.childCount)
        window.release(replacement)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertEquals(4, overlay.descendants.filterIsInstance<PinCard>().count())
        overlay.descendants.filterIsInstance<TextView>().first { it.contentDescription == "收纳" }.performClick()
        assertEquals(1, dismissed.size)
        assertEquals(3, overlay.descendants.filterIsInstance<PinCard>().count())
    }

    @Test
    fun partialLaunchFailureClosesWindowsAndFallsBackToTheWholeSnapshot() {
        failAt = "child-1"
        panels.show(File("."), pins, {}, {}, {})
        assertEquals(2, opened.size)
        assertTrue(closed.containsAll(opened))
        assertTrue(windows.all { it.current == null })
        assertEquals(4, overlay.descendants.filterIsInstance<PinCard>().count())
        panels.close()
        assertEquals(0, overlay.childCount)
    }

    @Test
    fun missingViewAfterLaunchTimesOutAndLateArrivalIsClosed() {
        panels.show(File("."), pins.take(2), {}, {}, {})
        val first = windows.first()
        first.attach(opened.first().second, PinCard(overlay.context))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertEquals(2, overlay.descendants.filterIsInstance<PinCard>().count())
        assertEquals(opened.toSet(), closed.toSet())
        val last = windows.last()
        val late = PinCard(overlay.context)
        last.attach(opened.last().second, late)
        assertNull(last.current)
        assertEquals(opened.last(), closed.last())
        last.release(late)
    }
}
