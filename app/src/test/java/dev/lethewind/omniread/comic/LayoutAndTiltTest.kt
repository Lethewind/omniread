package dev.lethewind.omniread.comic

import dev.lethewind.omniread.Region
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutAndTiltTest {
    @Test fun coverWidePagesAndUnpairedPortraitKeepTheSameParityOnJumpAndReverse() {
        val aspects = listOf(.7f, .6f, .8f, .7f, 1.6f, .6f, .6f, .6f)
        val calls = mutableListOf<Int>()
        val book = ComicLayout(aspects.size) {
            calls += it
            aspects[it]
        }
        fun show(page: Int, turns: Int = 0, options: Options = Options()) =
            book.arrange(Position(page), options, 1600f, 900f, turns).slots.map { it.page }

        assertEquals(listOf(0), show(-1))
        assertEquals(listOf(0), calls)
        assertEquals(listOf(2, 1), show(0, 1))
        assertEquals(listOf(1, 2), show(2, options = Options(rtl = false)))
        assertEquals(listOf(3), show(2, 1))
        assertEquals(listOf(4), show(3, 1))
        assertEquals(listOf(6, 5), show(4, 1))
        assertEquals(listOf(6, 5), show(999, -1))
        assertEquals(listOf(4), show(6, -1))
        assertEquals(listOf(7), show(6, 2))
        assertEquals(listOf(1, 0), show(0, options = Options(cover = false)))
        assertEquals(listOf(2), show(2, options = Options(mode = ReadingMode.SINGLE)))
        assertEquals(aspects.indices.toList(), calls)
        assertEquals(1, Options().turnForSide(-1))
        assertEquals(-1, Options(rtl = false).turnForSide(-1))
    }

    @Test fun stripScrollAcrossUnequalPagesClampsAtEndsWithoutAnArcGap() {
        val book = ComicLayout(3) { listOf(.5f, 1f, .25f)[it] }
        fun show(page: Int, scroll: Float) =
            book.arrange(Position(page), Options(ReadingMode.STRIP), 400f, 600f, scroll = scroll)
        val layout = show(0, 820f)
        assertEquals(Position(1, .05f), layout.position)
        assertEquals(listOf(1, 2), layout.slots.map { it.page })
        val (top, lower) = layout.slots
        for (u in listOf(.1f, .5f, .9f)) {
            assertEquals(top.project(u, 1f).y, lower.project(u, 0f).y, .001f)
        }
        assertEquals(Position(0), show(1, -1000f).position)
        val last = show(0, 10000f)
        assertEquals(2, last.position.page)
        assertEquals(600f, last.slots.last().bottom, .01f)
        assertEquals(listOf(0, 1, 2), show(1, 0f).slots.map { it.page })
    }

    @Test fun shortFinalStripPageIsBookmarkableAndScrollsBackWithoutJumping() {
        val book = ComicLayout(2) { if (it == 0) .5f else 2f }
        fun view(position: Position, scroll: Float = 0f) =
            book.arrange(position, Options(ReadingMode.STRIP), 400f, 600f, scroll = scroll)
        val last = view(Position(1))
        assertEquals(1, last.position.page)
        assertEquals(600f, last.slots.last().bottom, .01f)
        assertEquals(last.slots.last().top, view(last.position).slots.last().top, .01f)
        val reverse = view(last.position, -70f)
        assertEquals(0, reverse.position.page)
        assertEquals(last.slots.last().top + 70f, reverse.slots.last().top, .01f)
    }

    @Test fun inverseArcHitTestAndCornerAndBodyDragsRespectPageBounds() {
        val pages = ComicLayout(3) { .65f }.arrange(Position(1), Options(), 1400f, 900f).slots
        val (left, right) = pages
        assertEquals(left.project(1f, 0f).y, right.project(0f, 0f).y, .001f)
        assertTrue(left.project(1f, 0f).y > left.project(0f, 0f).y)
        assertNull(right.hit(right.left + 1, right.top + 1))
        val bubble = Bubble(right.page, Region(.2f, .15f, .6f, .55f))
        fun drag(u: Float, v: Float): BoxDrag {
            val point = right.project(u, v)
            val back = right.hit(point.x, point.y)!!
            assertEquals(u, back.x, .0001f)
            assertEquals(v, back.y, .0001f)
            return checkNotNull(BoxDrag.begin(bubble, right, point.x, point.y, 18f))
        }
        val moved = drag(.4f, .4f).update(Point(2f, -1f)).box
        assertEquals(1f, moved.right, .0001f)
        assertEquals(0f, moved.top, .0001f)
        assertEquals(.4f, moved.bottom, .0001f)
        val smaller = drag(.2f, .15f).update(Point(.99f, .99f)).box
        assertEquals(.03f, smaller.right - smaller.left, .0001f)
        assertEquals(.025f, smaller.bottom - smaller.top, .0001f)
        assertEquals(1f, drag(.6f, .55f).update(Point(2f, 2f)).box.bottom, .0001f)
        assertFalse(bubble.box.contains(Point(.8f, .2f)))
    }

    @Test fun recliningAndUprightPosesDetectTheSameRollAndIgnoreNods() {
        val roll = RelativeRoll()
        val flat = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val upright = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
        val c = .8660254f
        assertEquals(0f, roll.degrees(flat)!!, .001f)
        assertEquals(30f, roll.degrees(floatArrayOf(c, .5f, 0f, -.5f, c, 0f, 0f, 0f, 1f))!!, .001f)
        assertEquals(0f, roll.degrees(floatArrayOf(1f, 0f, 0f, 0f, c, -.5f, 0f, .5f, c))!!, .001f)
        assertNull(roll.degrees(upright))
        roll.reset()
        assertEquals(0f, roll.degrees(upright)!!, .001f)
        assertEquals(30f, roll.degrees(floatArrayOf(c, .5f, 0f, 0f, 0f, -1f, -.5f, c, 0f))!!, .001f)
    }

    @Test fun gyroOnlyHeadsetIgnoresBiasAndTurnsOnceForASustainedLean() {
        val gyro = GyroRoll()
        val gate = TiltGate()
        fun sample(ms: Long, velocity: Float): Int =
            gate.sample(gyro.degrees(velocity, ms * 1_000_000), ms, 15)
        assertEquals(0, sample(10, .01f))
        assertEquals(0, sample(110, .01f))
        assertEquals(0, sample(210, -3f))
        assertEquals(0, sample(320, 0f))
        assertEquals(1, sample(430, 0f))
        assertEquals(0, sample(600, 0f))
        assertEquals(0f, gyro.degrees(-3f, 2_000_000_000L), .001f)
        gyro.reset()
        assertEquals(0f, gyro.degrees(-3f, 2_010_000_000L), .001f)
    }

    @Test fun sustainedLeanRequiresNeutralRearmAndCooldownAndCanBeDisabled() {
        val gate = TiltGate()
        fun feed(ms: Long, roll: Float, threshold: Int = 15) = gate.sample(roll, ms, threshold)
        assertEquals(0, feed(0, 5f))
        assertEquals(0, feed(50, 22f))
        assertEquals(0, feed(200, 19f))
        assertEquals(0, feed(300, 21f))
        assertEquals(0, feed(519, 24f))
        assertEquals(1, feed(520, 23f))
        assertEquals(0, feed(770, 30f))
        assertEquals(0, feed(790, 6f))
        assertEquals(0, feed(840, 23f))
        assertEquals(0, feed(950, 5f))
        assertEquals(0, feed(1100, 5f))
        assertEquals(0, feed(1150, -18f))
        assertEquals(0, feed(1390, -18f))
        assertEquals(0, feed(1420, -18f))
        assertEquals(-1, feed(1640, -18f))
        for (ms in 1700L..3000L step 100) assertEquals(0, feed(ms, -40f))
        assertEquals(0, feed(3100, 25f, 0))
        assertEquals(0, feed(3500, -25f, 0))
        assertEquals(0, feed(3600, 170f, 25))
        assertEquals(0, feed(3700, -172f, 25))
        assertEquals(0, feed(4100, -172f, 25))
        assertEquals(0, feed(4200, -160f, 25))
        assertEquals(1, feed(4420, -160f, 25))
        gate.reset()
        assertEquals(0, feed(4490, -1f))
        assertEquals(0, feed(4500, 25f))
        assertEquals(0, feed(5300, 25f))
    }
}
