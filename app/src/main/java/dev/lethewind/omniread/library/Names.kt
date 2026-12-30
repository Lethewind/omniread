package dev.lethewind.omniread.library

internal val naturalOrder = Comparator<String> { left, right ->
    var a = 0
    var b = 0
    while (a < left.length && b < right.length) {
        if (left[a] in '0'..'9' && right[b] in '0'..'9') {
            val aStart = a
            val bStart = b
            while (a < left.length && left[a] in '0'..'9') a++
            while (b < right.length && right[b] in '0'..'9') b++
            val x = left.substring(aStart, a).trimStart('0')
            val y = right.substring(bStart, b).trimStart('0')
            val digits = x.length.compareTo(y.length)
            if (digits != 0) return@Comparator digits
            val value = x.compareTo(y)
            if (value != 0) return@Comparator value
            val padding = (a - aStart).compareTo(b - bStart)
            if (padding != 0) return@Comparator padding
        } else {
            val diff = left[a++].lowercaseChar().compareTo(right[b++].lowercaseChar())
            if (diff != 0) return@Comparator diff
        }
    }
    val length = (left.length - a).compareTo(right.length - b)
    if (length != 0) length else left.compareTo(right)
}

private val imageTypes = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif")
private val bookTypes = setOf("cbz", "zip", "pdf", "omnipack") + imageTypes
private val archiveMimes = setOf(
    "application/pdf", "application/zip", "application/x-zip-compressed",
    "application/vnd.comicbook+zip", "application/x-cbz", "application/cbz",
)

internal fun String.isImageName() = substringAfterLast('.', "").lowercase() in imageTypes

internal fun String.isBookName() = substringAfterLast('.', "").lowercase() in bookTypes

internal fun String.isPackName() = endsWith(".omnipack", ignoreCase = true)

internal fun String.isImageMime() = startsWith("image/") && substringAfter('/') in imageTypes

internal fun String.isBookMime() = this in archiveMimes || isImageMime()

internal fun String.bookTitle(): String = if (isBookName()) substringBeforeLast('.') else this

internal fun String.isHiddenName() = startsWith('.') || equals("__MACOSX", ignoreCase = true)
