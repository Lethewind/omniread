package dev.lethewind.omniread.panels

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import dev.lethewind.omniread.dp
import java.io.File
import kotlin.math.roundToInt

/** Only the cards consume touch events. The rest of the overlay belongs to the reader. */
internal class FloatingPanels(private val overlay: FrameLayout) : FrameLayout(overlay.context) {
    private val windows = mutableMapOf<String, FloatingCard>()
    /** Width taken by the initial rails. The reader keeps its page between them. */
    var leftRail = 0
        private set
    var rightRail = 0
        private set

    init {
        clipChildren = false
    }

    fun render(items: Map<RailSlot, PinContent>) {
        val ids = items.values.map { it.pin.id }
        for (id in windows.keys - ids) {
            val card = checkNotNull(windows.remove(id)).view
            card.release()
            removeView(card)
        }
        if (items.isEmpty()) {
            overlay.removeView(this)
            return
        }
        for ((slot, item) in items) {
            val window = windows.getOrPut(item.pin.id) {
                FloatingCard(slot).also { addView(it.view) }
            }
            window.bind(slot, item)
        }
        if (parent == null) overlay.addView(this, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val gap = minOf(context.dp(12), width / 10, height / 10)
        val left = windows.values.count { it.slot.left }
        val right = windows.size - left
        val maxRows = maxOf(left, right, 1)
        val preferredRows = ((height - gap) / (context.dp(192) + gap)).coerceIn(1, maxRows)
        fun columns(rows: Int) = (left + rows - 1) / rows + (right + rows - 1) / rows

        // Wrap a long rail inwards if there is room for another column.
        val rows = (preferredRows..maxRows).firstOrNull {
            columns(it) * (context.dp(192) + gap) <= width - gap
        } ?: maxRows
        val columnCount = columns(rows).coerceAtLeast(if (width >= context.dp(400)) 2 else 1)
        // Leave a readable page between the rails wherever the window is wide enough.
        val page = minOf((height * .74f).toInt(), width / 2)
        val beside = maxOf((width - page - gap) / columnCount - gap, context.dp(176))
        val cardWidth = minOf(context.dp(300), beside, (width - gap) / columnCount - gap)
        fun rail(count: Int) = if (count == 0) 0 else gap + (count + rows - 1) / rows * (cardWidth + gap)
        leftRail = rail(left)
        rightRail = rail(right)
        val available = (height - gap) / rows - gap
        // A whole page is taller than most excerpts. Give it the height it needs where there is room.
        fun preferred(window: FloatingCard) =
            minOf(available, if (window.whole) cardWidth * 4 / 3 + context.dp(44) else context.dp(264))
        val rowHeight = windows.values.maxOfOrNull(::preferred) ?: 0
        for (window in windows.values) {
            val slot = window.slot
            val offset = gap + (slot.rank / rows) * (cardWidth + gap)
            val x = if (slot.left) offset else width - offset - cardWidth
            val y = gap + (slot.rank % rows) * (rowHeight + gap)
            window.place(Bounds(x, y, cardWidth, preferred(window)), width, height)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private data class Bounds(val x: Int, val y: Int, val width: Int, val height: Int) {
        fun fit(viewWidth: Int, viewHeight: Int): Bounds {
            val w = width.coerceIn(0, viewWidth)
            val h = height.coerceIn(0, viewHeight)
            return Bounds(x.coerceIn(0, viewWidth - w), y.coerceIn(0, viewHeight - h), w, h)
        }
    }

    private inner class FloatingCard(var slot: RailSlot) {
        private val grip = Grip(context)
        val view = PinCard(context, grip).apply {
            contentDescription = "拖动移动摘图"
            setOnTouchListener(drag(resize = false))
            grip.setOnTouchListener(drag(resize = true))
        }
        private var manual: Bounds? = null
        private var directory: File? = null
        var whole = false
            private set

        fun bind(position: RailSlot, item: PinContent) {
            if (directory != item.directory || position.left != slot.left) manual = null
            directory = item.directory
            slot = position
            whole = item.pin.region == WHOLE
            view.bind(item)
        }

        fun place(initial: Bounds, width: Int, height: Int) {
            val area = (manual ?: initial).fit(width, height)
            with(view.layoutParams as LayoutParams) {
                gravity = Gravity.TOP or Gravity.LEFT
                leftMargin = area.x
                topMargin = area.y
                this.width = area.width
                this.height = area.height
            }
        }

        private fun drag(resize: Boolean): View.OnTouchListener {
            var startX = 0f
            var startY = 0f
            var start = Bounds(0, 0, 0, 0)
            return View.OnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        view.bringToFront()
                        view.parent.requestDisallowInterceptTouchEvent(true)
                        start = Bounds(view.left, view.top, view.width, view.height)
                        startX = event.rawX
                        startY = event.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - startX).roundToInt()
                        val dy = (event.rawY - startY).roundToInt()
                        val area = if (resize) {
                            start.copy(
                                width = (start.width + dx).coerceAtLeast(context.dp(192)),
                                height = (start.height + dy).coerceAtLeast(context.dp(152)),
                            )
                        } else {
                            start.copy(x = start.x + dx, y = start.y + dy)
                        }
                        manual = area.fit(width, height)
                        requestLayout()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        view.parent.requestDisallowInterceptTouchEvent(false)
                }
                true
            }
        }
    }
}

/** Two short strokes that follow the corner. They wake up under a pointer and rest almost unseen. */
private class Grip(context: Context) : View(context) {
    private val unit = context.dp(1).toFloat()
    private val halo = stroke(3.6f, 0x33FFFFFF)
    private val line = stroke(1.6f, 0xFF77746E.toInt())

    private fun stroke(width: Float, tint: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = unit * width
        color = tint
    }

    init {
        contentDescription = "拖动缩放"
        tooltipText = "拖动缩放"
        alpha = .55f
    }

    override fun onHoverChanged(hovered: Boolean) {
        super.onHoverChanged(hovered)
        animate().alpha(if (hovered) 1f else .55f).setDuration(120)
    }

    override fun onDraw(canvas: Canvas) {
        val edge = width - unit * 8
        for (paint in arrayOf(halo, line)) {
            canvas.drawArc(edge - unit * 22, edge - unit * 22, edge, edge, 18f, 54f, false, paint)
        }
    }
}
