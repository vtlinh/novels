package dev.vtlinh.noveldownloader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.LruCache
import java.io.File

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

    /* Whether this phone can show these bytes as a picture, no side of it
       under `minSide`. Reads only the size, not the whole image. */
    fun isPicture(bytes: ByteArray, minSide: Int = 1): Boolean =
        measured { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }.shortSide >= minSide

    /* The same for a file. A file that is not there is not a picture. */
    fun isPicture(file: File): Boolean =
        measured { BitmapFactory.decodeFile(file.path, it) }.shortSide > 0

    private val BitmapFactory.Options.shortSide get() = minOf(outWidth, outHeight)

    private fun measured(decode: (BitmapFactory.Options) -> Unit) =
        BitmapFactory.Options().apply { inJustDecodeBounds = true }.also(decode)

    /* The longest side a cover the user picks is kept at. The reader and the
       notification decode the whole file, so a full-size photo must not
       become the cover as it is. */
    const val MAX_SIDE = 1200

    /* A picture the user picked, shrunk to cover size and the right way up.
       Null when it cannot be opened. */
    fun decodePicked(ctx: Context, uri: Uri): Bitmap? {
        /* before Android 9 a photo taken sideways stays sideways */
        if (Build.VERSION.SDK_INT < 28) return ChapterImages.thumb(ctx, uri, MAX_SIDE)?.let { shrink(it) }
        return try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (w, h) = fitInside(info.size.width, info.size.height, MAX_SIDE)
                decoder.setTargetSize(w, h)
            }
        } catch (e: Exception) { null }
    }

    /* A picture from a book file, shrunk to cover size. Null when it cannot
       be opened or its short side is under `minSide`. */
    fun decodeFitted(picture: ByteArray, minSide: Int = 1): Bitmap? {
        val opts = measured { BitmapFactory.decodeByteArray(picture, 0, picture.size, it) }
        if (opts.shortSide < minSide) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = maxOf(1, maxOf(opts.outWidth, opts.outHeight) / MAX_SIDE)
        return BitmapFactory.decodeByteArray(picture, 0, picture.size, opts)?.let { shrink(it) }
    }

    /* At most cover size. The picture handed in is used up. */
    fun shrink(bmp: Bitmap): Bitmap {
        val (w, h) = fitInside(bmp.width, bmp.height, MAX_SIDE)
        return Bitmap.createScaledBitmap(bmp, w, h, true).also { if (it !== bmp) bmp.recycle() }
    }

    /* Width and height scaled down, never up, so neither passes maxSide. */
    internal fun fitInside(width: Int, height: Int, maxSide: Int): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= maxSide) return width to height
        fun scaled(side: Int) = (side.toLong() * maxSide / longest).toInt().coerceAtLeast(1)
        return scaled(width) to scaled(height)
    }
}
