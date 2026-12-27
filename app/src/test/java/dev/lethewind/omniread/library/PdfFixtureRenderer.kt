package dev.lethewind.omniread.library

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import java.io.IOException

// Robolectric's API 35 PdfProcessor calls the Android-only FileDescriptor.getOwnerId$().
// Keep the substitute confined to tests that open the single-page fixture.
@Implements(PdfRenderer::class)
class PdfFixtureRenderer {
    @Implementation
    fun __constructor__(source: ParcelFileDescriptor) {
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(source).use { it.readBytes() }
        if (!bytes.contentEquals(pdf())) throw IOException("Unexpected PDF fixture")
    }

    @Implementation
    fun getPageCount() = 1

    @Implementation
    fun openPage(index: Int): PdfRenderer.Page {
        check(index == 0)
        return Shadow.newInstanceOf(PdfRenderer.Page::class.java)
    }

    @Implementation
    fun close() = Unit
}

@Implements(PdfRenderer.Page::class)
class PdfFixturePage {
    @Implementation
    fun getWidth() = 200

    @Implementation
    fun getHeight() = 300

    @Implementation
    fun render(destination: Bitmap, clip: Rect?, transform: Matrix?, mode: Int) {
        check(clip == null && transform == null && mode == PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        destination.eraseColor(Color.BLUE)
    }

    @Implementation
    fun close() = Unit
}
