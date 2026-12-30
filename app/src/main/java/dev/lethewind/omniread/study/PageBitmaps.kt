package dev.lethewind.omniread.study

import android.graphics.Bitmap
import android.util.LruCache

/**
 * Rendered pages of one document, shared by the visible page and its prerendered neighbours.
 * Evicted bitmaps are left to the collector, because a frame may still be drawing them.
 */
internal class PageBitmaps(previewBytes: Int = 16 * 1024 * 1024, val tileBytes: Int = 48 * 1024 * 1024) {
    private data class Key(val page: Int, val raster: Raster)

    private val previews = object : LruCache<Int, Bitmap>(previewBytes) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }
    private val tiles = object : LruCache<Key, Bitmap>(tileBytes) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }

    fun preview(page: Int): Bitmap? = previews.get(page)
    fun putPreview(page: Int, image: Bitmap) { previews.put(page, image) }
    fun tile(page: Int, raster: Raster): Bitmap? = tiles.get(Key(page, raster))
    fun putTile(page: Int, raster: Raster, image: Bitmap) { tiles.put(Key(page, raster), image) }

    /** Drops tiles that no current page or zoom step can use. */
    fun retainTiles(keep: (Int, Raster) -> Boolean) {
        for (key in tiles.snapshot().keys) if (!keep(key.page, key.raster)) tiles.remove(key)
    }

    fun clear() {
        previews.evictAll()
        tiles.evictAll()
    }
}
