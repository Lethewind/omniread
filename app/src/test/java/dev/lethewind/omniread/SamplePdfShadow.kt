package dev.lethewind.omniread

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

/**
 * The desktop JDK lacks FileDescriptor.getOwnerId used by API 35 PdfProcessor.
 * Only UI tests install these shadows. Each fixture is a 72 dpi raster of the
 * corresponding bundled PDF page. The app supplies the scale, translation and clip.
 */
@Implements(PdfRenderer::class)
class SamplePdfShadow {
    private lateinit var input: ParcelFileDescriptor

    @Implementation
    fun __constructor__(descriptor: ParcelFileDescriptor) {
        input = descriptor
    }

    @Implementation fun getPageCount() = 3

    @Implementation
    fun openPage(index: Int): PdfRenderer.Page {
        require(index in 0..2)
        val page = Shadow.newInstanceOf(PdfRenderer.Page::class.java)
        Shadow.extract<SamplePageShadow>(page).number = index
        return page
    }

    @Implementation fun close() = input.close()
}

@Implements(PdfRenderer.Page::class)
class SamplePageShadow {
    var number: Int = 0
    @Implementation fun getIndex() = number
    @Implementation fun getWidth() = 612
    @Implementation fun getHeight() = 792
    @Implementation fun getTextContents(): List<*> = emptyList<Any>()

    @Implementation
    fun render(output: Bitmap, clip: Rect?, transform: Matrix?, mode: Int) {
        require(mode == PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        val resource = checkNotNull(javaClass.getResourceAsStream("/paper/page-$number.png"))
        val preview = resource.use { BitmapFactory.decodeStream(it) }
        val canvas = Canvas(output)
        val bounds = clip ?: Rect(0, 0, output.width, output.height)
        canvas.clipRect(bounds)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        if (transform == null) canvas.drawBitmap(preview, null, bounds, paint)
        else canvas.drawBitmap(preview, transform, paint)
        preview.recycle()
    }

    @Implementation fun close() = Unit
}
