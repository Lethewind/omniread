package dev.lethewind.omniread.comic

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import dev.lethewind.omniread.Glass
import dev.lethewind.omniread.Ink
import dev.lethewind.omniread.dp
import dev.lethewind.omniread.glass
import kotlin.math.abs

/** Appears only while the head is leaning. The dot reaches an end mark when the page will turn. */
internal class LeanGauge(context: Context) : View(context) {
    private var lean = 0f
    private var armed = true
    private val unit = context.dp(1).toFloat()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }

    init {
        background = context.glass(16, 0xE61A1B1E.toInt())
        visibility = INVISIBLE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(value: Float, ready: Boolean) {
        lean = value.coerceIn(-1f, 1f)
        armed = ready
        visibility = if (abs(value) > .3f || !ready) VISIBLE else INVISIBLE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val middle = height / 2f
        val reach = width / 2f - unit * 20
        paint.strokeWidth = unit * 3
        paint.color = Glass.active
        canvas.drawLine(width / 2f - reach, middle, width / 2f + reach, middle, paint)
        paint.color = if (armed) Ink.accent else Ink.faint
        for (side in intArrayOf(-1, 1)) {
            val x = width / 2f + side * reach
            canvas.drawLine(x, middle - unit * 5, x, middle + unit * 5, paint)
        }
        canvas.drawLine(width / 2f, middle, width / 2f + reach * lean, middle, paint)
        canvas.drawCircle(width / 2f + reach * lean, middle, unit * 5, paint)
    }
}
