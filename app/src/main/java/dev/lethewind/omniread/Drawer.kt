package dev.lethewind.omniread

import android.content.Context
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes

/** One right-hand sheet shared by the shelf and both readers. It stays inside the host window. */
class Drawer(context: Context, private val changed: (Boolean) -> Unit) : FrameLayout(context) {
    private val panel = context.column()
    private val heading = context.label("", 21, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val caption = context.label("", 14, Ink.muted).apply {
        setLineSpacing(context.dp(3).toFloat(), 1f)
    }
    private val body = FrameLayout(context)
    private val footer = context.row()
    private var closed: () -> Unit = {}
    var isOpen = false
        private set

    init {
        visibility = GONE
        setBackgroundColor(0x8C08090A.toInt())
        setOnClickListener { close() }
        val inset = context.dp(24)
        panel.apply {
            background = context.glass(30, Glass.sheet, 28)
            isClickable = true
            setPadding(inset, context.dp(20), inset, context.dp(20))
            addView(context.row().apply {
                gravity = Gravity.TOP
                addView(context.column().apply {
                    addView(heading)
                    addView(caption, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { topMargin = context.dp(8) })
                addView(context.iconAction(R.drawable.ic_close, "关闭抽屉", tap = ::close))
            })
            addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = context.dp(18) })
            addView(footer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) })
        }
        addView(panel, LayoutParams(context.dp(440), MATCH_PARENT, Gravity.END).apply {
            val margin = context.dp(16)
            setMargins(margin, margin, margin, margin)
        })
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val margins = context.dp(32)
        panel.layoutParams.width = minOf(context.dp(440), MeasureSpec.getSize(widthMeasureSpec) - margins)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun open(title: String, detail: String, content: View, scroll: Boolean = true, onClose: () -> Unit = {}) {
        finish()
        heading.text = title
        describe(detail)
        body.removeAllViews()
        body.addView(if (scroll) ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(content)
        } else content, MATCH_PARENT, MATCH_PARENT)
        footer.removeAllViews()
        footer.visibility = GONE
        closed = onClose
        panel.accessibilityPaneTitle = title
        animate().cancel()
        if (!isOpen) {
            isOpen = true
            alpha = 0f
            panel.translationX = context.dp(36).toFloat()
        }
        visibility = VISIBLE
        bringToFront()
        animate().alpha(1f).setDuration(160).withEndAction(null)
        panel.animate().translationX(0f).setDuration(200)
        changed(true)
    }

    fun title(value: String) {
        heading.text = value
    }

    fun describe(value: String) {
        caption.text = value
        caption.visibility = if (value.isEmpty()) GONE else VISIBLE
    }

    fun footer(vararg buttons: TextView) {
        footer.visibility = VISIBLE
        buttons.forEachIndexed { index, button ->
            footer.addView(button, LinearLayout.LayoutParams(0, context.dp(48), 1f).apply {
                if (index > 0) marginStart = context.dp(10)
            })
        }
    }

    private fun finish() {
        val action = closed
        closed = {}
        action()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
        finish()
        animate().alpha(0f).setDuration(120).withEndAction {
            visibility = GONE
            body.removeAllViews()
        }
        changed(false)
    }
}

/** A persistent label and inline error keep the form legible while the keyboard is open. */
class Field(context: Context, title: String, hint: String, value: String = "", password: Boolean = false) : LinearLayout(context) {
    private val problem = context.label("", 13, Ink.alert).apply { visibility = GONE }
    val input = context.editor(hint, single = true).apply {
        if (password) {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
            imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        setText(value)
    }
    val value get() = input.text.toString().trim()

    init {
        orientation = VERTICAL
        addView(context.label(title, 14, Ink.muted, true))
        addView(input, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(problem, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
    }

    fun reject(message: String) {
        problem.text = message
        problem.visibility = VISIBLE
        input.requestFocus()
    }

    fun accept() {
        problem.visibility = GONE
    }
}

fun Context.editor(hintText: String, single: Boolean = false) = EditText(this).apply {
    // Must precede minHeight, which it would otherwise reset.
    if (single) setSingleLine()
    hint = hintText
    setTextColor(Ink.text)
    setHintTextColor(Ink.faint)
    textSize = 15f
    minHeight = dp(48)
    background = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rounded(Glass.well, 16, 0x8CF4F4F6.toInt()))
        addState(intArrayOf(), rounded(Glass.well, 16))
    }
    setPadding(dp(14), dp(10), dp(14), dp(10))
}

/** Icon, title and one explanatory line. */
fun Context.option(@DrawableRes image: Int, title: String, detail: String, tap: (View) -> Unit) = row().apply {
    isFocusable = true
    minimumHeight = dp(72)
    setPadding(dp(16), dp(12), dp(14), dp(12))
    background = surface(Glass.fill, 20)
    addView(View(context).apply { background = icon(image, Ink.muted, 22) }, dp(22), dp(22))
    addView(column().apply {
        addView(label(title, 16, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        addView(label(detail, 13, Ink.muted).apply {
            setPadding(0, dp(6), 0, 0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(14) })
    setOnClickListener(tap)
}

fun LinearLayout.stack(view: View, gap: Int = 14) {
    addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = if (childCount == 0) 0 else context.dp(gap)
    })
}
