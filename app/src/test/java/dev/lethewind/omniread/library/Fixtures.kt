package dev.lethewind.omniread.library

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun image(width: Int, height: Int = 30): ByteArray {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(Color.RED)
    return ByteArrayOutputStream().use {
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        bitmap.recycle()
        it.toByteArray()
    }
}

internal fun archive(vararg entries: Pair<String, ByteArray>): ByteArray {
    val bytes = ByteArrayOutputStream()
    ZipOutputStream(bytes).use { zip ->
        for ((name, data) in entries) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(data)
            zip.closeEntry()
        }
    }
    return bytes.toByteArray()
}

internal fun pdf(): ByteArray {
    // All ASCII, so each string offset is also its byte offset in the cross-reference table.
    val paint = "0 0 1 rg 0 0 200 300 re f\n"
    val objects = listOf(
        "<< /Type /Catalog /Pages 2 0 R >>",
        "<< /Type /Pages /Count 1 /Kids [3 0 R] >>",
        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 300] /Resources <<>> /Contents 4 0 R >>",
        "<< /Length " + paint.length + " >>\nstream\n" + paint + "endstream",
    )
    val data = StringBuilder("%PDF-1.4\n")
    val offsets = objects.mapIndexed { index, value ->
        val offset = data.length
        data.append(index + 1).append(" 0 obj\n").append(value).append("\nendobj\n")
        offset
    }
    val xref = data.length
    data.append("xref\n0 5\n0000000000 65535 f \n")
    offsets.forEach { data.append(it.toString().padStart(10, '0')).append(" 00000 n \n") }
    data.append("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n").append(xref).append("\n%%EOF\n")
    return data.toString().toByteArray()
}
