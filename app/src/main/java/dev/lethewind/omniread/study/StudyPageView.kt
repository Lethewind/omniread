package dev.lethewind.omniread.study

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import dev.lethewind.omniread.Ink
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class Paper(val label: String, val swatch: Int, val tint: ColorMatrixColorFilter?) {
    WHITE("原色", 0xFFFFFFFF.toInt(), null),
    // Black becomes warm brown and white becomes cream, which softens both ends of the contrast.
    SEPIA("暖纸", 0xFFF5EFE2.toInt(), palette(0.757f, 0.757f, 0.729f, 52f, 46f, 40f)),
    NIGHT("护眼深色", 0xFF1D1C1B.toInt(), night()),
}

private fun palette(r: Float, g: Float, b: Float, red: Float, green: Float, blue: Float) =
    ColorMatrixColorFilter(floatArrayOf(
        r, 0f, 0f, 0f, red,
        0f, g, 0f, 0f, green,
        0f, 0f, b, 0f, blue,
        0f, 0f, 0f, 1f, 0f,
    ))

/** Inverts lightness but keeps hue, so that a blue series in a chart stays blue. */
private fun night(): ColorMatrixColorFilter {
    val rotation = arrayOf(
        floatArrayOf(-0.574f, 1.430f, 0.144f), floatArrayOf(0.426f, 0.430f, 0.144f), floatArrayOf(0.426f, 1.430f, -0.856f),
    )
    val ink = floatArrayOf(219f, 214f, 205f)
    val paper = floatArrayOf(29f, 28f, 27f)
    val matrix = FloatArray(20)
    for (row in 0..2) {
        for (column in 0..2) matrix[row * 5 + column] = -(ink[row] - paper[row]) / 255f * rotation[row][column]
        matrix[row * 5 + 4] = ink[row]
    }
    matrix[18] = 1f
    return ColorMatrixColorFilter(matrix)
}

internal class StudyPageView(
    context: Context,
    private val scope: CoroutineScope,
    private val document: StudyDocument,
    private val turn: (Int) -> Unit,
    private val changed: () -> Unit,
    private val message: (String) -> Unit,
) : View(context) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val unit = context.dp(1).toFloat()
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val shade = Paint().apply { color = 0x8C0C0D10.toInt() }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF141416.toInt()
        setShadowLayer(unit * 14, 0f, unit * 4, 0x99000000.toInt())
    }
    private val pill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Ink.text
        textSize = unit * 14
    }
    private val corner = Path()
    private val bitmaps = document.bitmaps
    private var preview: Bitmap? = null
    private var pageSize: PageSize? = null
    private var view: Viewport? = null
    private var pageJob: Job? = null
    private var tileJob: Job? = null
    private var aheadJob: Job? = null
    private var spotJob: Job? = null
    private var spotStart = 0L
    /** What the last jump pointed at, in page coordinates. Never part of the selection. */
    var spots = emptyList<Region>()
        private set
    private var forward = true
    private var visible = emptyList<Raster>()
    var paper = Paper.WHITE
        private set
    private var failure = false
    private var startX = 0f
    private var startY = 0f
    private var pinching = false
    private var previousAllowed = true
    private var nextAllowed = true
    var page = 0
        private set
    var region: Region? = null
        private set
    var selecting = false
        private set
    val percentage get() = ((view?.zoom ?: 1f) * 100).roundToInt()

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            update(view?.zoomBy(detector.scaleFactor, detector.focusX, detector.focusY))
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            // A pinch rarely lands on exactly 100%, and a sheet that is barely larger would only wobble.
            if ((view?.zoom ?: 1f) < 1.05f) resetZoom()
        }
    }).apply { isQuickScaleEnabled = false }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            // Panning towards an edge is not yet a wish to leave the page. The next swipe is.
            previousAllowed = view?.leftEdge == true
            nextAllowed = view?.rightEdge == true
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent) = performClick()

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val current = view ?: return false
            update(if (current.zoom > 1f) current.focus(wholePage) else current.zoomBy(2f, e.x, e.y))
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (!pinching && view?.zoom != 1f) update(view?.pan(-distanceX, -distanceY))
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val zoom = view?.zoom ?: return false
            if (pinching || e1 == null) return false
            val dx = e2.x - e1.x
            val steep = abs(e2.y - e1.y) * if (zoom > 1f) 2 else 1
            if (abs(dx) < context.dp(48) || abs(dx) <= steep) return false
            if (!(if (dx < 0f) nextAllowed else previousAllowed)) return false
            turn(if (dx < 0f) 1 else -1)
            return true
        }
    })

    fun show(source: SourcePage) {
        pageJob?.cancel()
        tileJob?.cancel()
        aheadJob?.cancel()
        clearSpots()
        visible = emptyList()
        preview = null
        view = null
        pageSize = null
        failure = false
        selecting = false
        if (source.page != page) forward = source.page > page
        page = source.page
        region = source.region.takeUnless { it == wholePage }
        contentDescription = "第 ${page + 1} 页"
        invalidate()
        changed()
        // A prerendered page replaces the previous one within the same frame.
        val ready = bitmaps.preview(source.page)
        val known = document.knownSize(source.page)
        if (ready != null && known != null) {
            preview = ready
            pageSize = known
            fit()
            return
        }
        pageJob = scope.launch {
            try {
                pageSize = document.size(source.page)
                fit()
                preview = document.preview(source.page)
                invalidate()
                prerender()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failure = true
                invalidate()
            }
        }
    }

    /** Marks what [find] returns for a moment, once the page is on screen. Any later move wins. */
    fun spotlight(find: suspend () -> List<Region>) {
        clearSpots()
        spotJob = scope.launch {
            val found = try {
                find()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The jump itself succeeded. Only the marker is missing.
                emptyList()
            }
            pageJob?.join()
            if (found.isEmpty() || preview == null || selecting) return@launch
            spots = found
            spotStart = SystemClock.uptimeMillis()
            while (SystemClock.uptimeMillis() - spotStart < Spotlight.DURATION) {
                invalidate()
                delay(16)
            }
            spots = emptyList()
            invalidate()
        }
    }

    private fun clearSpots() {
        spotJob?.cancel()
        spotJob = null
        if (spots.isEmpty()) return
        spots = emptyList()
        invalidate()
    }

    private fun fitTiles(index: Int): List<Raster> {
        val size = document.knownSize(index)
        return if (size == null || width <= 0 || height <= 0) emptyList() else Viewport(size, width, height).visibleTiles()
    }

    private fun bytes(rasters: List<Raster>) = rasters.sumOf { it.width.toLong() * it.height * 4 }

    /** Renders the neighbours once everything on screen is sharp, the likelier one first. */
    private fun prerender() {
        aheadJob?.cancel()
        // Reading the visible tiles also makes them the last ones to be evicted.
        if (preview == null || visible.isEmpty() || visible.count { bitmaps.tile(page, it) != null } < visible.size) return
        val current = page
        val step = if (forward) 1 else -1
        val neighbours = listOf(current + step, current - step).filter { it in 0 until document.pageCount }
        val scales = setOfNotNull(visible.first().scale, fitTiles(current).firstOrNull()?.scale)
        bitmaps.retainTiles { index, tile ->
            if (index == current) tile.scale in scales
            else index in neighbours && tile.scale == fitTiles(index).firstOrNull()?.scale
        }
        val allowance = (bitmaps.tileBytes - bytes(visible)) / 2
        aheadJob = scope.launch {
            delay(120)
            try {
                for (index in neighbours) {
                    document.preview(index)
                    val wanted = fitTiles(index)
                    if (bytes(wanted) <= allowance) for (tile in wanted) document.tile(index, tile)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The page reports its own failure if the reader goes there.
            } catch (_: OutOfMemoryError) {
                // Prerendering is optional.
            }
        }
    }

    fun use(next: Paper) {
        paper = next
        paint.colorFilter = paper.tint
        changed()
        invalidate()
    }

    fun toggleSelection() {
        clearSpots()
        selecting = region == null && !selecting
        region = null
        changed()
        invalidate()
    }

    private fun fit() {
        val size = pageSize ?: return
        if (width > 0 && height > 0) {
            update(Viewport(size, width, height).focus(region ?: wholePage))
        }
    }

    fun zoom(factor: Float) = update(view?.zoomBy(factor))

    fun resetZoom() = update(view?.focus(wholePage))

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w <= 0 || h <= 0) return
        if (view == null) fit() else update(view?.resize(w, h))
    }

    private fun update(next: Viewport?) {
        if (next == null) return
        val previous = percentage
        view = next
        if (percentage != previous) changed()
        invalidate()
        val wanted = next.visibleTiles()
        if (visible == wanted) return
        visible = wanted
        tileJob?.cancel()
        aheadJob?.cancel()
        val current = page
        tileJob = scope.launch {
            delay(40)
            try {
                for (tile in wanted) {
                    if (bitmaps.tile(current, tile) != null) continue
                    document.tile(current, tile)
                    invalidate()
                }
                prerender()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message("高清分块读取失败，请重新缩放")
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val current = view
        if (current == null || (preview == null && visible.none { bitmaps.tile(page, it) != null })) {
            val status = if (failure) "此页读取失败" else "正在读取页面…"
            canvas.drawText(status, width / 2f, height / 2f, hint)
            return
        }
        val pageBox = current.box(wholePage)
        val sheet = pageBox.rect().apply { intersect(0f, 0f, width.toFloat(), height.toFloat()) }
        canvas.drawRect(sheet, shadow)
        canvas.save()
        canvas.clipRect(sheet)
        preview?.let { canvas.drawBitmap(it, null, pageBox.rect(), paint) }
        for (tile in visible) {
            val bitmap = bitmaps.tile(page, tile) ?: continue
            canvas.drawBitmap(bitmap, null, current.box(tile).rect(), paint)
        }
        region?.let {
            val box = current.box(it).rect()
            canvas.save()
            canvas.clipOutRect(box)
            canvas.drawPaint(shade)
            canvas.restore()
            drawSelection(canvas, box)
        }
        drawSpots(canvas, current)
        canvas.restore()
        if (paper == Paper.NIGHT) {
            border.color = 0x24FFFFFF
            border.strokeWidth = unit
            canvas.drawRect(sheet, border)
        }
        if (selecting && region == null) {
            // The dark line keeps the frame visible on white paper.
            border.color = 0xCC0C0D10.toInt()
            border.strokeWidth = unit * 4
            canvas.drawRect(sheet.left + unit, sheet.top + unit, sheet.right - unit, sheet.bottom - unit, border)
            border.color = Ink.accent
            border.strokeWidth = unit * 2
            canvas.drawRect(sheet.left + unit, sheet.top + unit, sheet.right - unit, sheet.bottom - unit, border)
            badge(canvas, "拖动框选图表或段落", sheet.centerX(), sheet.top + unit * 30)
        }
    }

    private fun drawSpots(canvas: Canvas, current: Viewport) {
        if (spots.isEmpty()) return
        val strength = Spotlight.strength(SystemClock.uptimeMillis() - spotStart)
        if (strength <= 0f) return
        fun faded(color: Int, alpha: Int) = (color and 0xFFFFFF) or ((alpha * strength).roundToInt() shl 24)
        val radius = unit * 5
        for (spot in spots) {
            val box = current.box(spot).rect().apply { inset(-unit * 4, -unit * 4) }
            pill.color = faded(Ink.accent, 0x30)
            canvas.drawRoundRect(box, radius, radius, pill)
            border.color = faded(0x0C0C0D10, 0xA0)
            border.strokeWidth = unit * 4
            canvas.drawRoundRect(box, radius, radius, border)
            border.color = faded(Ink.accent, 0xFF)
            border.strokeWidth = unit * 2
            canvas.drawRoundRect(box, radius, radius, border)
        }
    }

    private fun drawSelection(canvas: Canvas, box: RectF) {
        border.color = 0xCC0C0D10.toInt()
        border.strokeWidth = unit * 3
        canvas.drawRect(box, border)
        border.color = Ink.accent
        border.strokeWidth = unit * 1.5f
        canvas.drawRect(box, border)
        val reach = minOf(unit * 18, box.width() / 3, box.height() / 3)
        corner.rewind()
        for ((x, inwardX) in listOf(box.left to reach, box.right to -reach)) {
            for ((y, inwardY) in listOf(box.top to reach, box.bottom to -reach)) {
                corner.moveTo(x + inwardX, y)
                corner.lineTo(x, y)
                corner.lineTo(x, y + inwardY)
            }
        }
        border.color = 0xCC0C0D10.toInt()
        border.strokeWidth = unit * 7
        canvas.drawPath(corner, border)
        border.color = Ink.accent
        border.strokeWidth = unit * 4
        canvas.drawPath(corner, border)
    }

    private fun badge(canvas: Canvas, text: String, x: Float, y: Float) {
        val half = hint.measureText(text) / 2 + unit * 14
        pill.color = 0xF01C1D20.toInt()
        canvas.drawRoundRect(x - half, y - unit * 17, x + half, y + unit * 17, unit * 17, unit * 17, pill)
        canvas.drawText(text, x, y - (hint.ascent() + hint.descent()) / 2, hint)
    }

    private fun PageBox.rect() = RectF(left, top, right, bottom)

    override fun performClick(): Boolean = super.performClick()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (selecting) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    clearSpots()
                    startX = event.x
                    startY = event.y
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    region = view?.selection(startX, startY, event.x, event.y, context.dp(8).toFloat())
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        if (region == null) message("请在页面内拖出一个矩形") else selecting = false
                        changed()
                    }
                }
                MotionEvent.ACTION_CANCEL -> region = null
            }
            invalidate()
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) pinching = false
        if (event.pointerCount > 1) pinching = true
        scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(event)
        val delta = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        if (delta == 0f) return false
        update(view?.zoomBy(if (delta > 0f) 1.25f else 0.8f, event.x, event.y))
        return true
    }
}
