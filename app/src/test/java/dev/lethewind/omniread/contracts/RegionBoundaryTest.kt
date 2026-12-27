package dev.lethewind.omniread.contracts

import dev.lethewind.omniread.Region
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * [Region] is the normalized page rectangle persisted across versions.
 * Coordinates are relative to the original page, so the closed unit square
 * is the only valid range and degenerate boxes are rejected.
 */
class RegionBoundaryTest {

    @Test
    fun acceptsTheClosedUnitSquareAndItsCorners() {
        val fullPage = Region(0f, 0f, 1f, 1f)
        assertEquals(0f, fullPage.left, 0f)
        assertEquals(0f, fullPage.top, 0f)
        assertEquals(1f, fullPage.right, 0f)
        assertEquals(1f, fullPage.bottom, 0f)

        val smallBox = Region(0f, 0f, 0.0001f, 0.0001f)
        assertEquals(0.0001f, smallBox.right, 0f)
        assertEquals(0.0001f, smallBox.bottom, 0f)
    }

    @Test
    fun rejectsCoordinatesOutsideTheUnitSquare() {
        assertThrows(IllegalArgumentException::class.java) { Region(-0.01f, 0f, 1f, 1f) }
        assertThrows(IllegalArgumentException::class.java) { Region(0f, -0.01f, 1f, 1f) }
        assertThrows(IllegalArgumentException::class.java) { Region(0f, 0f, 1.01f, 1f) }
        assertThrows(IllegalArgumentException::class.java) { Region(0f, 0f, 1f, 1.01f) }
        assertThrows(IllegalArgumentException::class.java) { Region(1.01f, 0f, 1f, 1f) }
        assertThrows(IllegalArgumentException::class.java) { Region(0f, 1.01f, 1f, 1f) }
    }

    @Test
    fun rejectsZeroWidthAndZeroHeightBoxes() {
        assertThrows(IllegalArgumentException::class.java) { Region(0.5f, 0f, 0.5f, 1f) }
        assertThrows(IllegalArgumentException::class.java) { Region(0f, 0.5f, 1f, 0.5f) }
        assertThrows(IllegalArgumentException::class.java) { Region(0.5f, 0.5f, 0.5f, 0.5f) }
    }

    @Test
    fun rejectsReversedEdges() {
        assertThrows(IllegalArgumentException::class.java) { Region(0.8f, 0f, 0.2f, 1f) }
        assertThrows(IllegalArgumentException::class.java) { Region(0f, 0.8f, 1f, 0.2f) }
    }
}
