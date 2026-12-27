package dev.lethewind.omniread.comic

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import dev.lethewind.omniread.Ink
import dev.lethewind.omniread.dp
import kotlin.math.hypot
import kotlin.math.min

/** All page painting is finished before a frame arrives here. Only light, transitions and handles are live. */
internal class ComicSurface(
    context: Context,
    private val resize: () -> Unit,
    private val tap: (Float, Float, Boolean) -> Unit,
    private val scroll: (Float) -> Unit,
    private val move: (Bubble, Bubble) -> Unit,
) : View(context) {
    var frame: Frame? = null
        set(value) {
            val before = field
            field = value
            stage = value?.let(::Stage)
            fade?.cancel()
            fading = null
            val turned = before != null && value != null && before.position.page != value.position.page
            if (turned && isAttachedToWindow && !before.strip && !value.strip) crossfade(before)
            invalidate()
        }
    var selection: Bubble? = null
        set(value) {
            field = value
            invalidate()
        }
    private val unit = context.dp(1).toFloat()
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val light = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF0E0F11.toInt()
        setShadowLayer(unit * 44, 0f, 0f, 0x2EE8E0D4)
    }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x8C0C0D10.toInt()
        strokeWidth = unit * 5
    }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ink.accent
        strokeWidth = unit * 2
    }
    private val dest = RectF()
    private val border = Path()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var stage: Stage? = null
    private var fading: Stage? = null
    private var fade: ValueAnimator? = null
    private var mix = 1f
    private var ripple: ValueAnimator? = null
    private var touched: Bubble? = null
    private var wave = 0f
    private var center: Float? = null
    private var drag: BoxDrag? = null
    private var down = Point(0f, 0f)
    private var moving = false

    private val Frame.strip get() = pages.firstOrNull()?.slot?.bend?.let { it.stripExtra > 0f } == true

    /** Lighting follows the same arc as the pages, and is built once per frame. */
    private inner class Stage(val frame: Frame) {
        private val shape = Path()
        private val curve: Shader?
        private val gutter: Shader?

        init {
            val slots = frame.pages.map { it.slot }
            if (slots.isEmpty() || frame.strip) {
                curve = null
                gutter = null
            } else {
                // The warped bitmap has hard pixel steps along its arc. One pixel further in, an
                // anti-aliased clip along the same curve hides them.
                for ((page, slot) in slots.withIndex()) for (i in 0..24) {
                    val p = slot.project(i / 24f, 0f)
                    if (page == 0 && i == 0) shape.moveTo(p.x, p.y + 1.5f) else shape.lineTo(p.x, p.y + 1.5f)
                }
                for (slot in slots.reversed()) for (i in 24 downTo 0) {
                    val p = slot.project(i / 24f, 1f)
                    shape.lineTo(p.x, p.y - 1.5f)
                }
                shape.close()
                val left = slots.first().left
                val right = slots.last().let { it.left + it.width }
                curve = LinearGradient(
                    left, 0f, right, 0f, intArrayOf(0x17FFFFFF, 0, 0, 0x17FFFFFF), null, Shader.TileMode.CLAMP,
                )
                gutter = if (slots.size < 2) null else {
                    val seam = slots[1].left
                    val reach = min(slots[0].width, slots[1].width) * .085f
                    LinearGradient(
                        seam - reach, 0f, seam + reach, 0f,
                        intArrayOf(0, 0x14FFFFFF, 0x1F000000, 0x70000000, 0x1F000000, 0x14FFFFFF, 0),
                        floatArrayOf(0f, .2f, .36f, .5f, .64f, .8f, 1f), Shader.TileMode.CLAMP,
                    )
                }
            }
        }

        fun draw(canvas: Canvas) {
            canvas.save()
            // Until the next frame is ready, keep the previous geometry centred in the new bounds.
            if (frame.width > 0 && (frame.width != width || frame.height != height)) {
                val scale = min(width.toFloat() / frame.width, height.toFloat() / frame.height)
                canvas.translate((width - frame.width * scale) / 2, (height - frame.height * scale) / 2)
                canvas.scale(scale, scale)
            }
            // A strip continues past both edges. Only the glow of a whole page may spill out.
            if (curve != null) canvas.drawPath(shape, glow)
            else canvas.clipRect(0f, 0f, frame.width.toFloat(), frame.height.toFloat())
            if (curve != null) canvas.clipPath(shape)
            for (page in frame.pages) {
                val slot = page.drawing
                dest.set(slot.left, slot.top, slot.left + slot.width, slot.bottom)
                canvas.drawBitmap(page.image, null, dest, imagePaint)
            }
            for (shader in listOfNotNull(curve, gutter)) {
                light.shader = shader
                canvas.drawPath(shape, light)
            }
            canvas.restore()
        }
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            performClick()
            tap(e.x, e.y, false)
            return true
        }

        override fun onLongPress(e: MotionEvent) = tap(e.x, e.y, true)

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            scroll(distanceY)
            return true
        }
    })

    init {
        contentDescription = "漫画画面"
        isClickable = true
    }

    private fun crossfade(before: Frame) {
        fading = Stage(before)
        mix = 0f
        fade = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 190
            addUpdateListener {
                mix = it.animatedValue as Float
                if (mix >= 1f) fading = null
                invalidate()
            }
            start()
        }
    }

    /** A brief ring confirms which balloon changed without covering the artwork. */
    fun ripple(bubble: Bubble) {
        if (!isAttachedToWindow) return
        ripple?.cancel()
        touched = bubble
        ripple = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                wave = it.animatedValue as Float
                if (wave >= 1f) touched = null
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        fade?.cancel()
        ripple?.cancel()
        fading = null
        touched = null
        mix = 1f
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = resize()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!changed || !isAttachedToWindow) return
        animate().cancel()
        scaleX = 1f
        scaleY = 1f
        translationY = 0f
        val location = IntArray(2).also(::getLocationInWindow)
        val before = center
        val now = location[1] + height / 2f
        center = now
        val drawn = frame ?: return
        if (before == null || drawn.strip || drawn.width == 0 || drawn.width != width) return
        // Showing or hiding the controls resizes the page. Travel between both sizes smoothly.
        val scale = drawn.height.toFloat() / height
        if (scale !in .6f..1.6f) return
        scaleX = scale
        scaleY = scale
        translationY = before - now
        animate().scaleX(1f).scaleY(1f).translationY(0f).setDuration(220).setInterpolator(DecelerateInterpolator())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val before = fading
        if (before == null) stage?.draw(canvas)
        else for ((scene, alpha) in listOf(before to 1f - mix, stage to mix)) {
            canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (alpha * 255).toInt())
            scene?.draw(canvas)
            canvas.restore()
        }
        touched?.let { bubble ->
            val slot = slot(bubble) ?: return@let
            trace(slot, bubble, unit * 7 * wave)
            outline.style = Paint.Style.STROKE
            outline.alpha = ((1f - wave) * 230).toInt()
            canvas.drawPath(border, outline)
            outline.alpha = 255
        }
        val selected = selection ?: return
        val slot = slot(selected) ?: return
        trace(slot, selected, 0f)
        canvas.drawPath(border, halo)
        outline.style = Paint.Style.STROKE
        canvas.drawPath(border, outline)
        outline.style = Paint.Style.FILL
        val box = selected.box
        for (u in floatArrayOf(box.left, box.right)) for (v in floatArrayOf(box.top, box.bottom)) {
            val p = slot.project(u, v)
            canvas.drawCircle(p.x, p.y, unit * 8, outline)
            light.shader = null
            light.color = Ink.onAccent
            canvas.drawCircle(p.x, p.y, unit * 4, light)
        }
    }

    private fun trace(slot: Slot, bubble: Bubble, grow: Float) {
        val box = bubble.box
        border.rewind()
        for (i in 0..16) {
            val p = slot.project(box.left + (box.right - box.left) * i / 16, box.top)
            val x = p.x + grow * (i / 8f - 1)
            if (i == 0) border.moveTo(x, p.y - grow) else border.lineTo(x, p.y - grow)
        }
        for (i in 16 downTo 0) {
            val p = slot.project(box.left + (box.right - box.left) * i / 16, box.bottom)
            border.lineTo(p.x + grow * (i / 8f - 1), p.y + grow)
        }
        border.close()
    }

    private fun slot(bubble: Bubble?) = frame?.pages?.firstOrNull { it.slot.page == bubble?.page }?.slot

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val slot = slot(selection)
        val x = event.x
        val y = event.y
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val selected = selection
            drag = if (selected != null && slot != null) {
                BoxDrag.begin(selected, slot, x, y, context.dp(22).toFloat())
            } else null
            down = Point(x, y)
            moving = false
        }
        val handle = drag
        if (handle == null || slot == null) {
            gestures.onTouchEvent(event)
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (hypot(x - down.x, y - down.y) > slop) moving = true
                if (moving) selection = handle.update(slot.normalized(x, y))
            }
            MotionEvent.ACTION_UP -> {
                drag = null
                if (moving) {
                    val updated = handle.update(slot.normalized(x, y))
                    selection = updated
                    move(handle.bubble, updated)
                } else {
                    performClick()
                    tap(x, y, false)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                selection = handle.bubble
                drag = null
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(event)
        scroll(-event.getAxisValue(MotionEvent.AXIS_VSCROLL) * context.dp(64))
        return true
    }
}
