package dev.lethewind.omniread

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes

/**
 * One slim capsule floating below the page. Settings that change rarely live in a tray, which
 * lies over the page instead of pushing it away.
 * Both scroll sideways when a window is narrower than their content.
 */
internal class Ornament(context: Context) : LinearLayout(context) {
    private val tray = Strip(context)
    private val main = Strip(context)

    private class Strip(context: Context) : HorizontalScrollView(context) {
        val capsule = context.capsule()

        init {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            clipChildren = false
            // Leaves room for the shadow, which a scrolling container would otherwise cut.
            setPadding(context.dp(20), context.dp(6), context.dp(20), context.dp(10))
            addView(capsule)
        }
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        tray.visibility = GONE
        addView(tray, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = -context.dp(6) })
        addView(main, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    fun build(content: LinearLayout.() -> Unit) = fill(main, content)

    fun buildTray(content: (LinearLayout.() -> Unit)?) {
        tray.visibility = if (content == null) GONE else VISIBLE
        if (content == null) tray.capsule.removeAllViews() else fill(tray, content)
    }

    private fun fill(part: Strip, content: LinearLayout.() -> Unit) {
        // Directional input continues from the same place after a button changes the set.
        val focused = part.capsule.indexOfChild(part.capsule.focusedChild)
        part.capsule.removeAllViews()
        part.capsule.content()
        if (focused >= 0) part.capsule.getChildAt(minOf(focused, part.capsule.childCount - 1))?.requestFocus()
        part.scrollTo(0, 0)
    }
}

/** An icon whose words appear on hover and in screen readers. */
internal fun LinearLayout.tool(@DrawableRes icon: Int, name: String, active: Boolean = false, tap: () -> Unit) =
    context.iconAction(icon, name, BAR, tap).apply {
        symbol(icon, active)
        if (active) background = context.surface(Glass.active)
        append(this, 1)
    }

/** A captioned choice or command inside a capsule. */
internal fun LinearLayout.command(
    text: String, @DrawableRes icon: Int = 0, active: Boolean = false, primary: Boolean = false, tap: () -> Unit,
): TextView = context.action(text, primary, icon, tap).apply {
    minHeight = context.dp(BAR)
    setPadding(context.dp(14), 0, context.dp(14), 0)
    if (!primary) {
        select(active)
        if (icon != 0) glyph(icon, if (active) Ink.accent else Ink.muted)
        if (!active) setTextColor(if (icon == 0) Ink.muted else Ink.text)
    }
    append(this, 0)
}

internal fun LinearLayout.note(text: String) = append(context.label(text, 13, Ink.muted).apply {
    minHeight = context.dp(BAR)
    setPadding(context.dp(12), 0, context.dp(12), 0)
}, 0)

private const val BAR = 42
