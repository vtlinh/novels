package dev.vtlinh.noveldownloader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache

/* Cover thumbnails for the Library rows and the chapter list header,
   decoded once and kept. Both screens decoded the cover file on the main
   thread at every bind (the chapter list twice per open), and the Library
   once per row per render.

   The key carries the file's modification time and length, so a cover
   fetched again is decoded afresh instead of the old picture staying. */
object Covers {

    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /* Null when there is no cover file or it does not decode. */
    fun thumb(ctx: Context, slug: String): Bitmap? {
        val file = DownloadEngine.coverFile(ctx, slug)
        if (!file.exists()) return null
        val key = "$slug|${file.lastModified()}|${file.length()}"
        cache.get(key)?.let { return it }
        val bmp = try {
            BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 2 })
        } catch (e: Exception) { null } ?: return null
        cache.put(key, bmp)
        return bmp
    }
}
