package dev.lethewind.omniread

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.ImageView
import java.util.Random
import kotlin.math.max
import kotlin.math.roundToInt

/** Film grain of at most two percent or so. It also hides banding in the long, dark gradients. */
private val grain: Bitmap by lazy {
    val size = 256
    val random = Random(7)
    val pixels = IntArray(size * size) {
        val strength = (random.nextGaussian() * 2.6).roundToInt().coerceIn(-7, 7)
        if (strength >= 0) strength shl 24 or 0xFFFFFF else -strength shl 24
    }
    Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}

/** A quiet charcoal room with a little ambient light. Positions and radii are fractions of the bounds. */
class Room(private val top: Int, private val bottom: Int, private vararg val lights: Light) : Drawable() {
    class Light(val x: Float, val y: Float, val radius: Float, val color: Int)

    private val fill = Paint(Paint.DITHER_FLAG)
    private var shaders = emptyList<Shader>()

    override fun onBoundsChange(bounds: Rect) {
        val reach = max(bounds.width(), bounds.height()).toFloat()
        shaders = if (reach <= 0f) emptyList() else buildList {
            add(LinearGradient(0f, bounds.top.toFloat(), 0f, bounds.bottom.toFloat(), top, bottom, Shader.TileMode.CLAMP))
            for (light in lights) add(RadialGradient(
                bounds.left + light.x * bounds.width(), bounds.top + light.y * bounds.height(), light.radius * reach,
                light.color, light.color and 0xFFFFFF, Shader.TileMode.CLAMP,
            ))
            add(BitmapShader(grain, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT))
        }
    }

    override fun draw(canvas: Canvas) {
        for (shader in shaders) {
            fill.shader = shader
            canvas.drawRect(bounds, fill)
        }
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.OPAQUE

    companion object {
        private val NIGHT = 0xFF0C0D10.toInt()
        private val CHARCOAL = 0xFF141519.toInt()
        fun hall() = Room(NIGHT, CHARCOAL, Light(.3f, -.1f, .6f, 0x1CE9DCC8), Light(.95f, 1.05f, .5f, 0x12E9DCC8))
        fun cinema() = Room(0xFF090A0C.toInt(), 0xFF0E0F12.toInt(), Light(.5f, .46f, .6f, 0x14E9DCC8))
        fun study() = Room(NIGHT, CHARCOAL, Light(.5f, .1f, .7f, 0x1FEFE6D8))
    }
}

/** The enlarged thumbnail reads as frosted glass without a runtime blur pass. */
internal class Frost(cover: Bitmap, private val radius: Float, private val rim: Drawable) : Drawable() {
    // Page borders would become bright bars, so sample the middle of the artwork.
    private val small = Bitmap.createBitmap(
        cover, cover.width / 5, cover.height / 5, (cover.width * 3 / 5).coerceAtLeast(1), (cover.height * 3 / 5).coerceAtLeast(1),
    ).let { Bitmap.createScaledBitmap(it, 6, 8, true) }
        .let { Bitmap.createScaledBitmap(it, 48, 64, true) }
        .let { Bitmap.createScaledBitmap(it, 192, 256, true) }
    private val image = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val box = RectF()

    override fun onBoundsChange(bounds: Rect) {
        box.set(bounds)
        rim.bounds = bounds
        if (box.isEmpty) return
        image.shader = BitmapShader(small, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(fill(small, box))
        }
        // The colour of the cover glows next to it and fades towards the text.
        shade.shader = LinearGradient(
            box.left, box.top, box.right, box.bottom,
            intArrayOf(0x9E141519.toInt(), 0xD1141519.toInt(), 0xEB141519.toInt()), null, Shader.TileMode.CLAMP,
        )
    }

    override fun draw(canvas: Canvas) {
        canvas.drawRoundRect(box, radius, radius, image)
        canvas.drawRoundRect(box, radius, radius, shade)
        rim.draw(canvas)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

private fun fill(bitmap: Bitmap, box: RectF) = Matrix().apply {
    val scale = max(box.width() / bitmap.width, box.height() / bitmap.height)
    setScale(scale, scale)
    postTranslate(box.centerX() - bitmap.width * scale / 2, box.centerY() - bitmap.height * scale / 2)
}

/** A hardback with a hinge, a page block and light across its jacket, or a loose stack of matte sheets. */
class CoverView(context: Context) : ImageView(context) {
    var kind = Kind.COMIC
        set(value) {
            field = value
            shaded = null
            invalidate()
        }
    private val unit = context.dp(1).toFloat()
    // A wide, soft shadow places the book in the room. A tight one keeps it on the shelf.
    private val ambient = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF111214.toInt()
        setShadowLayer(unit * 18, 0f, unit * 11, 0x99000000.toInt())
    }
    private val contact = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF111214.toInt()
        setShadowLayer(unit * 3, 0f, unit * 2, 0x99000000.toInt())
    }
    private val sheet = Paint(Paint.ANTI_ALIAS_FLAG)
    private val picture = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val spine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gloss = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private val lip = RectF()
    private var shaded: Bitmap? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // The margin holds the soft shadow and the edges of the sheets below.
        box.set(unit * SIDE, unit * TOP, w - unit * SIDE, h - unit * (HEIGHT - TOP))
        shaded = null
    }

    override fun onDraw(canvas: Canvas) {
        if (box.isEmpty) return
        val comic = kind == Kind.COMIC
        val radius = unit * if (comic) 4 else 2
        for (shadow in arrayOf(ambient, contact)) {
            canvas.drawRoundRect(box.left + unit, box.top + unit, box.right - unit, box.bottom - unit, radius, radius, shadow)
        }
        for (depth in 2 downTo 1) {
            // Hardback pages stay behind the boards. Loose sheets slide towards the lower right.
            val shift = unit * depth * if (comic) 1.25f else 1.75f
            sheet.color = if (depth == 2) 0xFF9F9B93.toInt() else 0xFFDAD6CC.toInt()
            val inset = if (comic) unit * 3 else -shift
            canvas.drawRoundRect(
                box.left + shift, box.top + if (comic) inset else shift, box.right + shift, box.bottom - inset, radius, radius, sheet,
            )
        }
        val bitmap = (drawable as? BitmapDrawable)?.bitmap
        if (bitmap == null) {
            sheet.color = Ink.raised
            canvas.drawRoundRect(box, radius, radius, sheet)
            drawable?.let {
                val half = (minOf(box.width(), box.height()) * .2f).toInt()
                val x = box.centerX().toInt()
                val y = box.centerY().toInt()
                it.setBounds(x - half, y - half, x + half, y + half)
                it.draw(canvas)
            }
            return
        }
        if (shaded !== bitmap) shade(bitmap)
        canvas.drawRoundRect(box, radius, radius, picture)
        if (comic) canvas.drawRoundRect(box, radius, radius, spine)
        canvas.drawRoundRect(box, radius, radius, gloss)
        if (comic) {
            // Light catches the top board only.
            lip.set(box.left + radius, box.top, box.right - radius, box.top + unit)
            sheet.color = 0x3DFFFFFF
            canvas.drawRect(lip, sheet)
        }
    }

    private fun shade(bitmap: Bitmap) {
        shaded = bitmap
        // Halving first keeps thin lettering smooth. One bilinear step from full size would skip pixels.
        var small: Bitmap = bitmap
        while (small.width > box.width() * 2 && small.height > box.height() * 2) {
            small = Bitmap.createScaledBitmap(small, small.width / 2, small.height / 2, true)
        }
        val scale = max(box.width() / small.width, box.height() / small.height)
        if (scale < 1f) small = Bitmap.createScaledBitmap(
            small, (small.width * scale).roundToInt().coerceAtLeast(1), (small.height * scale).roundToInt().coerceAtLeast(1), true,
        )
        picture.shader = BitmapShader(small, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(fill(small, box))
        }
        // Rounded back, hinge groove, then the raised edge of the front board.
        spine.shader = LinearGradient(
            box.left, 0f, box.left + box.width() * .085f, 0f,
            intArrayOf(0x4D000000, 0x26FFFFFF, 0x05000000, 0x66000000, 0x2BFFFFFF, 0),
            floatArrayOf(0f, .2f, .5f, .7f, .82f, 1f), Shader.TileMode.CLAMP,
        )
        // One slanted band, as from a tall window. Paper scatters more light than a jacket.
        val strength = if (kind == Kind.COMIC) 0x26FFFFFF else 0x12FFFFFF
        val far = if (kind == Kind.COMIC) 0x33000000 else 0x1A2A2010
        gloss.shader = LinearGradient(
            box.left, box.top, box.left + box.width() * 1.05f, box.top + box.width() * .72f,
            intArrayOf(0x0AFFFFFF, 0x0AFFFFFF, strength, 0x08FFFFFF, 0, far),
            floatArrayOf(0f, .24f, .4f, .47f, .62f, 1f), Shader.TileMode.CLAMP,
        )
    }

    companion object {
        private const val SIDE = 8
        private const val TOP = 6
        /** What the shadow adds around the cover, in dp. */
        const val WIDTH = SIDE * 2
        const val HEIGHT = 32
    }
}

/** A fine white thread with a faint glow. */
class ProgressLine(context: Context) : View(context) {
    var fraction = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }
    private val thick = resources.displayMetrics.density * 2.5f
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1FFFFFFF }
    private val thread = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ink.accent
        setShadowLayer(thick * 1.6f, 0f, 0f, 0x59FFFFFF)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(
        getDefaultSize(suggestedMinimumWidth, widthMeasureSpec), resolveSize((thick * 3).roundToInt(), heightMeasureSpec),
    )

    override fun onDraw(canvas: Canvas) {
        val top = (height - thick) / 2
        fun line(end: Float, paint: Paint) = canvas.drawRoundRect(0f, top, end, top + thick, thick, thick, paint)
        line(width.toFloat(), track)
        if (fraction > 0f) line(max(thick, width * fraction), thread)
    }
}

val Progress.fraction get() = if (total == 0) 0f else (page + 1f) / total
