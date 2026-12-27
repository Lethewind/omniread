package dev.lethewind.omniread.panels

import dev.lethewind.omniread.Pin
import dev.lethewind.omniread.Region
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun pin(page: Int, left: Boolean = true) =
    Pin("pin-$page", page, Region(0f, 0f, 1f, 1f), "page-$page.png", left)

class PanelSetTest {
    private var items = emptyMap<RailSlot, PinContent>()
    private val panels = PanelSet { items = it }

    @Test
    fun allSideCombinationsAllocateFourDistinctWindowsInReaderOrder() {
        for (mask in 0..15) {
            val pins = List(5) { pin(it, left = mask and (1 shl it) != 0) }
            panels.show(File("."), listOf(pins.first()) + pins, {}, {}, {})
            assertEquals(pins.take(4), items.values.map { it.pin })
            assertEquals((0..3).toSet(), items.keys.map { it.windowIndex }.toSet())
            items.forEach { (slot, content) ->
                assertEquals(content.pin.leftSide, slot.left)
                val previous = pins.take(content.pin.page).count { it.leftSide == slot.left }
                assertEquals(previous, slot.rank)
            }
        }
    }

    @Test
    fun synchronousReaderUpdateWinsOverDismissAndCloseIsTerminal() {
        val source = listOf(pin(0), pin(1), pin(2, false))
        panels.show(File("."), source, {}, { dismissed ->
            assertEquals(source.first(), dismissed)
            assertEquals(listOf(RailSlot(true, 0), RailSlot(false, 0)), items.keys.toList())
            panels.show(File("."), listOf(pin(5, false)), {}, {}, {})
        }, {})
        val first = items.values.first()
        first.dismiss(first.pin)
        assertEquals(pin(5, false), items.values.single().pin)

        panels.close()
        panels.close()
        panels.show(File("."), source, {}, {}, {})
        assertTrue(items.isEmpty())
    }
}
