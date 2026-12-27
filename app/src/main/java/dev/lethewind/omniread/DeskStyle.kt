package dev.lethewind.omniread

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import kotlin.math.roundToInt

/** Neutral, slightly warm greys. White is reserved for text, progress and the one main action. */
object Ink {
    val backdrop = 0xFF0C0D10.toInt()
    val raised = 0xFF242529.toInt()
    val text = 0xFFF3F2EF.toInt()
    val muted = 0xFFB7B5B0.toInt()
    val faint = 0xFF93918D.toInt()
    val accent = 0xFFF4F4F6.toInt()
    val onAccent = 0xFF0E0F12.toInt()
    val alert = 0xFFFFB3A7.toInt()
}

/** Translucent layers over a dark backdrop. They need no blur support from the compositor. */
object Glass {
    val fill = 0x0FFFFFFF
    val control = 0x17FFFFFF
    val hover = 0x24FFFFFF
    val active = 0x2BFFFFFF
    val line = 0x14FFFFFF
    /** Recessed grooves that hold a segmented control or a text field. */
    val well = 0x3D000000
    val smoke = 0xE61C1D20.toInt()
    val sheet = 0xFF1A1B1E.toInt()
}

/** Large enough to turn any control into a capsule. */
internal const val PILL = 28

// At 600 the platform also emboldens CJK glyphs, so mixed titles keep one weight.
private val strong: Typeface = Typeface.create(Typeface.DEFAULT, 600, false)

fun Context.dp(size: Int): Int = (size * resources.displayMetrics.density).roundToInt()

fun Context.rounded(color: Int, radius: Int = 14, ring: Int = 0) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
    if (ring != 0) setStroke(dp(2), ring)
}

/**
 * Smoked glass. Light enters at the top left corner and fades along the diagonal, both on the
 * face and on the bevel, so there is never an even outline. The shadow falls outside the bounds
 * and shows wherever the parent does not clip its children.
 */
internal class Pane(
    private val unit: Float, private val radius: Float, private val base: Int, private val depth: Float,
) : Drawable() {
    private val body = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = base
        if (depth > 0) setShadowLayer(depth, 0f, depth * .4f, 0x73000000)
    }
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val bevel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = unit
    }
    private val box = RectF()
    private val rim = RectF()

    override fun onBoundsChange(bounds: Rect) {
        box.set(bounds)
        if (box.isEmpty) return
        rim.set(box)
        rim.inset(unit / 2, unit / 2)
        // Forty-five degrees on every shape: project both corners on the same diagonal.
        val reach = (box.width() + box.height()) / 2
        fun diagonal(vararg stops: Pair<Float, Int>) = LinearGradient(
            box.left, box.top, box.left + reach, box.top + reach,
            stops.map { it.second }.toIntArray(), stops.map { it.first }.toFloatArray(), Shader.TileMode.CLAMP,
        )
        sheen.shader = diagonal(0f to 0x17FFFFFF, .45f to 0x08FFFFFF, 1f to 0x03FFFFFF)
        bevel.shader = diagonal(0f to 0x70FFFFFF, .22f to 0x2EFFFFFF, .6f to 0x08FFFFFF, 1f to 0)
    }

    override fun draw(canvas: Canvas) {
        if (box.isEmpty) return
        val curve = radius.coerceAtMost(minOf(box.width(), box.height()) / 2)
        if (base != 0) canvas.drawRoundRect(box, curve, curve, body)
        canvas.drawRoundRect(box, curve, curve, sheen)
        canvas.drawRoundRect(rim, curve - unit / 2, curve - unit / 2, bevel)
    }

    override fun getOutline(outline: Outline) = outline.setRoundRect(bounds, radius)
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** [base] is opaque wherever text could otherwise show through. [depth] is the reach of the shadow. */
fun Context.glass(radius: Int = 24, base: Int = 0, depth: Int = 0): Drawable =
    Pane(dp(1).toFloat(), dp(radius).toFloat(), base, dp(depth).toFloat())

/** Rest, pointer hover, keyboard focus and press share one shape. */
fun Context.surface(rest: Int, radius: Int = PILL, hover: Int = Glass.hover): Drawable {
    val solid = rest == Ink.accent
    val states = StateListDrawable().apply {
        // Focus is the only state with a ring. Directional input depends on it.
        addState(intArrayOf(android.R.attr.state_focused), rounded(hover, radius, if (solid) Ink.faint else Ink.accent))
        addState(intArrayOf(android.R.attr.state_hovered), rounded(hover, radius))
        addState(intArrayOf(), if (rest == 0) ColorDrawable(0) else rounded(rest, radius))
    }
    val ripple = if (solid) 0x26000000 else 0x33FFFFFF
    return RippleDrawable(ColorStateList.valueOf(ripple), states, rounded(-1, radius))
}

/** The one white capsule on a screen. */
fun Context.whiteCapsule(): Drawable = surface(Ink.accent, hover = -1)

fun Context.icon(@DrawableRes id: Int, color: Int = Ink.text, size: Int = 20): Drawable =
    checkNotNull(getDrawable(id)).mutate().apply {
        setTint(color)
        setBounds(0, 0, dp(size), dp(size))
    }

fun Context.label(value: String, size: Int = 16, color: Int = Ink.text, bold: Boolean = false) =
    TextView(this).styled(value, size, color, bold)

private fun <T : TextView> T.styled(value: String, size: Int, color: Int, bold: Boolean): T = apply {
    text = value
    textSize = size.toFloat()
    setTextColor(color)
    if (bold) typeface = strong
    gravity = Gravity.CENTER_VERTICAL
    includeFontPadding = false
}

/** Keeps a leading glyph next to its caption when the button is stretched. */
private class ActionView(context: Context) : TextView(context) {
    override fun setCompoundDrawablesRelative(start: Drawable?, top: Drawable?, end: Drawable?, bottom: Drawable?) {
        super.setCompoundDrawablesRelative(start, top, end, bottom)
        gravity = if (start == null) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START
    }

    override fun onDraw(canvas: Canvas) {
        val lines = layout
        val slack = if (compoundDrawablesRelative[0] == null || lines == null) 0f
            else (width - compoundPaddingLeft - compoundPaddingRight - lines.getLineWidth(0)).coerceAtLeast(0f)
        canvas.save()
        canvas.translate(slack / 2, 0f)
        super.onDraw(canvas)
        canvas.restore()
    }
}

fun Context.action(value: String, primary: Boolean = false, @DrawableRes icon: Int = 0, tap: () -> Unit): TextView =
    ActionView(this).styled(value, 14, if (primary) Ink.onAccent else Ink.text, true).apply {
        isSingleLine = true
        isFocusable = true
        gravity = Gravity.CENTER
        minHeight = dp(44)
        minWidth = dp(44)
        setPadding(dp(16), dp(6), dp(16), dp(6))
        if (icon != 0) glyph(icon, if (primary) Ink.onAccent else Ink.muted)
        background = if (primary) whiteCapsule() else surface(Glass.control)
        setOnClickListener { tap() }
    }

fun TextView.glyph(@DrawableRes id: Int, color: Int = Ink.muted, size: Int = 18) {
    setCompoundDrawablesRelative(context.icon(id, color, size), null, null, null)
    compoundDrawablePadding = context.dp(7)
}

/** The visible glyph stays small while the target remains comfortable for a ray or fingertip. */
fun Context.iconAction(@DrawableRes id: Int, description: String, size: Int = 44, tap: () -> Unit) =
    label("").apply {
        isFocusable = true
        val glyph = 20
        val inset = dp(size - glyph) / 2
        setPadding(inset, 0, inset, 0)
        width = dp(size)
        height = dp(size)
        background = surface(0)
        describe(description)
        symbol(id)
        setOnClickListener { tap() }
    }

/** Icons carry no caption, so screen readers and pointer hover share the same words. */
fun TextView.describe(value: String) {
    contentDescription = value
    tooltipText = value
}

fun TextView.symbol(@DrawableRes id: Int, active: Boolean = false, rest: Int = Ink.muted) {
    isSelected = active
    setCompoundDrawablesRelative(context.icon(id, if (active) Ink.accent else rest), null, null, null)
}

fun TextView.select(active: Boolean, rest: Int = 0) {
    isSelected = active
    setTextColor(if (active) Ink.text else Ink.muted)
    background = context.surface(if (active) Glass.active else rest)
}

fun Context.row() = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL
    orientation = LinearLayout.HORIZONTAL
}

fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

/** Related controls float in one capsule. */
fun Context.capsule() = row().apply {
    val inset = dp(3)
    setPadding(inset, inset, inset, inset)
    background = glass(PILL, Glass.smoke, 14)
}

fun Context.divider() = View(this).apply { setBackgroundColor(Glass.line) }

fun LinearLayout.divide() {
    addView(context.divider(), LinearLayout.LayoutParams(context.dp(1), context.dp(18)).apply {
        marginStart = context.dp(6)
        marginEnd = context.dp(6)
    })
}

fun LinearLayout.append(view: View, gap: Int = 10) {
    addView(view, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
        if (childCount > 0) {
            if (orientation == LinearLayout.VERTICAL) topMargin = context.dp(gap) else marginStart = context.dp(gap)
        }
    })
}
