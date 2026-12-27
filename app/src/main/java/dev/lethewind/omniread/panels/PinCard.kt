package dev.lethewind.omniread.panels

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import dev.lethewind.omniread.Ink
import dev.lethewind.omniread.R
import dev.lethewind.omniread.Region
import dev.lethewind.omniread.dp
import dev.lethewind.omniread.glass
import dev.lethewind.omniread.iconAction
import dev.lethewind.omniread.label
import dev.lethewind.omniread.rounded
import dev.lethewind.omniread.row
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PinCard(context: Context, resizeHandle: View? = null) : LinearLayout(context) {
    private val title = context.label("", 13, Ink.text, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val area = context.label("", 12, Ink.muted).apply { maxLines = 1 }
    private val image = PreviewImage(context)
    private val status = context.label("", 14, Ink.muted).apply { gravity = Gravity.CENTER }
    private val zoom = context.iconAction(R.drawable.ic_zoom, "缩放", BUTTON) { image.nextZoom() }
    private val preview = FrameLayout(context)
    private val scope = MainScope()
    private var load: Job? = null
    private var content: PinContent? = null

    init {
        orientation = VERTICAL
        // An independent window ends at the card, so only a card on the canvas can cast a shadow.
        background = context.glass(24, 0xC7303135.toInt(), if (resizeHandle == null) 0 else 20)
        val inset = context.dp(6)
        setPadding(inset, 0, inset, inset)
        val bar = context.row()
        bar.addView(title, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(8) })
        bar.addView(area, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(7) })
        bar.addView(View(context), LayoutParams(0, 1, 1f))
        fun button(icon: Int, label: String, onClick: (PinContent) -> Unit) =
            bar.addView(context.iconAction(icon, label, BUTTON) { content?.let(onClick) })
        bar.addView(zoom)
        button(R.drawable.ic_jump, "回跳") { it.jump(it.pin) }
        button(R.drawable.ic_spark, "伴读") { it.select(it.pin) }
        button(R.drawable.ic_collapse, "收纳") { it.dismiss(it.pin) }
        addView(bar, MATCH_PARENT, context.dp(42))
        preview.apply {
            background = context.rounded(0x33000000, 18)
            addView(image, MATCH_PARENT, MATCH_PARENT)
            addView(status, MATCH_PARENT, MATCH_PARENT)
            if (resizeHandle != null) addView(
                resizeHandle, FrameLayout.LayoutParams(context.dp(40), context.dp(40), Gravity.BOTTOM or Gravity.END),
            )
        }
        addView(preview, LayoutParams(MATCH_PARENT, 0, 1f))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // The page number and the three essential actions win over zoom on a very small card.
        val width = MeasureSpec.getSize(widthMeasureSpec)
        zoom.visibility = if (width >= context.dp(212)) VISIBLE else GONE
        area.visibility = if (width >= context.dp(276)) VISIBLE else GONE
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(item: PinContent) {
        val previous = content
        content = item
        val page = "第 ${item.pin.page + 1} 页"
        title.text = page
        area.text = if (item.pin.region == WHOLE) "全页" else "选区"
        image.contentDescription = "${page}摘图"
        val changed = previous?.directory != item.directory || previous.pin != item.pin
        val missing = load == null && image.drawable == null
        if (isAttachedToWindow && (changed || missing)) loadImage(item)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        content?.let(::loadImage)
    }

    private fun loadImage(item: PinContent) {
        clearImage()
        status.visibility = VISIBLE
        status.text = "加载中…"
        val directory = item.directory
        val name = item.pin.image
        load = scope.launch {
            val bitmap = withContext(Dispatchers.IO) { readPreview(directory, name) }
            if (bitmap == null) {
                status.text = "摘图不可用"
            } else {
                image.setImageBitmap(bitmap)
                // Continue the paper into the letterbox instead of framing it in black.
                preview.background = context.rounded(bitmap.getPixel(0, 0) or Color.BLACK, 18)
                status.visibility = GONE
            }
            load = null
        }
    }

    private fun clearImage() {
        load?.cancel()
        load = null
        image.setImageDrawable(null)
        preview.background = context.rounded(0x33000000, 18)
    }

    override fun onDetachedFromWindow() {
        clearImage()
        super.onDetachedFromWindow()
    }

    fun release() {
        content = null
        clearImage()
        scope.cancel()
    }
}

/** Fits the crop at rest. A zoomed crop follows the finger while the card itself stays put. */
private class PreviewImage(context: Context) : ImageView(context) {
    private var zoom = 1f
    private var focusX = .5f
    private var focusY = .5f
    private var lastX = 0f
    private var lastY = 0f

    private val frame = Path()

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun onDraw(canvas: Canvas) {
        canvas.clipPath(frame)
        super.onDraw(canvas)
    }

    fun nextZoom() {
        zoom = when (zoom) {
            1f -> 1.7f
            1.7f -> 2.8f
            else -> 1f
        }
        focusX = .5f
        focusY = .5f
        place()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        zoom = 1f
        place()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val curve = context.dp(18).toFloat()
        frame.rewind()
        frame.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), curve, curve, Path.Direction.CW)
        place()
    }

    private fun place() {
        val picture = drawable ?: return
        if (width == 0 || height == 0) return
        val scale = zoom * minOf(width.toFloat() / picture.intrinsicWidth, height.toFloat() / picture.intrinsicHeight)
        fun offset(view: Int, size: Float, focus: Float) =
            if (size <= view) (view - size) / 2 else (view / 2f - size * focus).coerceIn(view - size, 0f)
        imageMatrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(
                offset(width, picture.intrinsicWidth * scale, focusX), offset(height, picture.intrinsicHeight * scale, focusY),
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val picture = drawable
        if (zoom == 1f || picture == null) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_MOVE -> {
                val scale = zoom * minOf(width.toFloat() / picture.intrinsicWidth, height.toFloat() / picture.intrinsicHeight)
                fun shift(focus: Float, delta: Float, view: Int, size: Float): Float {
                    val margin = (view / size / 2).coerceAtMost(.5f)
                    return (focus - delta / size).coerceIn(margin, 1 - margin)
                }
                focusX = shift(focusX, event.x - lastX, width, picture.intrinsicWidth * scale)
                focusY = shift(focusY, event.y - lastY, height, picture.intrinsicHeight * scale)
                place()
            }
        }
        lastX = event.x
        lastY = event.y
        return true
    }
}

private const val BUTTON = 36
private const val MAX_EDGE = 1536
internal val WHOLE = Region(0f, 0f, 1f, 1f)

internal fun readPreview(directory: File, name: String): Bitmap? {
    if (name.isBlank() || File(name).isAbsolute) return null
    return try {
        val root = directory.canonicalFile
        val file = File(root, name).canonicalFile
        if (!file.toPath().startsWith(root.toPath()) || !file.isFile) return null
        file.inputStream().use { stream ->
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(stream, null, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) return null
            val edge = maxOf(options.outWidth, options.outHeight)
            options.inSampleSize = 1
            while (edge > MAX_EDGE.toLong() * options.inSampleSize) options.inSampleSize *= 2
            options.inJustDecodeBounds = false
            stream.channel.position(0)
            BitmapFactory.decodeStream(stream, null, options)
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
