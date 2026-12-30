package dev.lethewind.omniread.study

import dev.lethewind.omniread.Region

/** Strength of the frame that marks where a jump landed: a quick rise, one soft pulse, a slow fade. */
internal object Spotlight {
    const val DURATION = 2200L
    private const val RISE = 180L
    private const val FADE = 1400L
    private const val DIP = 0.4f

    fun strength(elapsed: Long): Float = when {
        elapsed < 0 || elapsed >= DURATION -> 0f
        elapsed < RISE -> smooth(elapsed.toFloat() / RISE)
        elapsed < FADE -> {
            val turn = (elapsed - RISE).toFloat() / (FADE - RISE) * 2
            1f - DIP * smooth(if (turn < 1f) turn else 2f - turn)
        }
        else -> 1f - smooth((elapsed - FADE).toFloat() / (DURATION - FADE))
    }

    private fun smooth(t: Float) = t * t * (3 - 2 * t)
}

/** Page fractions of a box in points. Null when nothing of it lies on the page. */
internal fun PageSize.region(box: PageBox): Region? {
    val left = (box.left / width).coerceIn(0f, 1f)
    val top = (box.top / height).coerceIn(0f, 1f)
    val right = (box.right / width).coerceIn(0f, 1f)
    val bottom = (box.bottom / height).coerceIn(0f, 1f)
    return if (left < right && top < bottom) Region(left, top, right, bottom) else null
}
