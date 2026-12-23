package dev.vtlinh.noveldownloader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/* What a PDF offers as its book's cover: its first pages drawn whole, since
   the front page usually is the cover however it was made, and then the
   pictures inside it. Taken while the file is in hand, because the library
   keeps a book's chapters and not its file. App-private and never backed
   up: the PDF can always be read again. */
object CoverPicks {

    private const val PAGES = 3
    private const val MAX_PICKS = 30
    /* smaller than this is an ornament or an icon */
    private const val MIN_SIDE = 150

    private fun dir(ctx: Context, slug: String) = File(ctx.noBackupFilesDir, "coverpicks/$slug")

    fun list(ctx: Context, slug: String): List<Uri> =
        dir(ctx, slug).listFiles().orEmpty()
            .filter { it.name.endsWith(".jpg") }.sortedBy { it.name }.map { Uri.fromFile(it) }

    fun delete(ctx: Context, slug: String) {
        /* a blank name would be every book's folder */
        if (slug.isNotBlank()) dir(ctx, slug).deleteRecursively()
    }

    /* Replaces what an earlier file offered. False when this one has
       nothing to show, and then the earlier pictures stay. */
    fun saveFromPdf(ctx: Context, slug: String, bytes: ByteArray): Boolean {
        val out = dir(ctx, slug)
        val before = out.listFiles().orEmpty()
        /* a new name every time, so a picture already chosen from the old
           set never turns into a different one */
        val stamp = System.currentTimeMillis()
        var saved = 0
        fun keep(bmp: Bitmap) {
            out.mkdirs()
            val file = File(out, "%d-%02d.jpg".format(java.util.Locale.ROOT, stamp, saved))
            var whole = false
            try {
                whole = file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            } catch (e: java.io.IOException) {
                /* this one is skipped; the next may be smaller */
            } finally {
                if (whole) saved++ else file.delete()
            }
        }
        /* each on its own: a file the system cannot draw may still hold
           pictures, and the other way round */
        optional { drawPages(ctx, bytes, ::keep) }
        optional {
            for (picture in ImportedBook.pdfPictures(bytes)) {
                if (saved >= MAX_PICKS) break
                decode(picture)?.let { keep(it); it.recycle() }
            }
        }
        if (saved == 0) return false
        before.forEach { it.delete() }
        return true
    }

    /* Choices for a cover are an extra: the book is already in the library
       when they are looked for, so no broken or huge file may turn that into
       a failed import, whose retry would add the book twice. */
    private inline fun optional(step: () -> Unit) {
        try { step() } catch (e: Exception) {} catch (e: OutOfMemoryError) {}
    }

    private fun drawPages(ctx: Context, bytes: ByteArray, keep: (Bitmap) -> Unit) {
        val file = File.createTempFile("cover", ".pdf", ctx.cacheDir)
        try {
            file.writeBytes(bytes)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { pdf ->
                    for (i in 0 until minOf(PAGES, pdf.pageCount)) {
                        val bmp = pdf.openPage(i).use(::draw)
                        keep(bmp)
                        bmp.recycle()
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    private fun draw(page: PdfRenderer.Page): Bitmap {
        /* a page is measured in points, so it is scaled up to cover size */
        val scale = Covers.MAX_SIDE.toFloat() / maxOf(page.width, page.height, 1)
        val bmp = Bitmap.createBitmap(
            (page.width * scale).toInt().coerceAtLeast(1),
            (page.height * scale).toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        /* paper: the page itself draws no background */
        bmp.eraseColor(Color.WHITE)
        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return bmp
    }

    private fun decode(picture: ByteArray): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(picture, 0, picture.size, opts)
        if (minOf(opts.outWidth, opts.outHeight) < MIN_SIDE) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = maxOf(1, maxOf(opts.outWidth, opts.outHeight) / Covers.MAX_SIDE)
        return BitmapFactory.decodeByteArray(picture, 0, picture.size, opts)?.let { Covers.shrink(it) }
    }
}
