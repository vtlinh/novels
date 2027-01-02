package dev.vtlinh.noveldownloader

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/* Chapter pictures are kept no wider than the app shows them, as lossy
   WebP. Slack sends a png of some 3 MB for a picture shown 1,090 pixels
   wide on a 1,200 pixel screen; that one is under 100 KB here. New
   pictures are saved this way. The ones saved before are converted once,
   in the background, and a picture saved twice under one chapter's name is
   kept once. */
object SmallPictures {

    /* Measured on three of the pictures Slack sends, 2.2 to 2.5 MB each: at
       75 they come to 35 to 81 KB, a little softer only when enlarged. AVIF
       would save 10 to 20 KB more a picture at the same quality, but encoding
       it takes a library larger than this whole app. */
    private const val QUALITY = 75

    const val EXT = ".webp"
    const val MIME = "image/webp"

    internal const val DONE_KEY = "smallPicturesDone"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)

    /* Where a picture converted since the app started, or a copy removed,
       is now. An open picture list still asks for it at its old address. */
    private val moved = ConcurrentHashMap<Uri, Uri>()

    tailrec fun current(uri: Uri): Uri {
        val now = moved[uri] ?: return uri
        return current(now)
    }

    /* A new picture was saved at an address an earlier one had. */
    fun savedAt(uri: Uri) { moved.remove(uri) }

    /* The whole screen's, not a window's: half a split screen must not
       decide how sharp a picture stays for good. */
    private fun shownWidth(): Int {
        val screen = Resources.getSystem().displayMetrics
        return shownWidth(screen.widthPixels, screen.heightPixels, screen.density)
    }

    internal fun shownWidth(screenW: Int, screenH: Int, density: Float): Int =
        (minOf(screenW, screenH) - (2 * PictureGallery.EDGE_DP * density).toInt()).coerceAtLeast(1)

    /* Never larger than the picture is. */
    internal fun fitWidth(w: Int, h: Int, maxW: Int): Pair<Int, Int> =
        if (w <= maxW) w to h
        else maxW to (h.toLong() * maxW / w).toInt().coerceAtLeast(1)

    /* How much of a picture to skip while reading it, so a huge scan fits in
       memory. Skipping is rough, so twice the wanted width is left for
       `scaled` to smooth. */
    internal fun sampleFor(w: Int, maxW: Int): Int {
        var sample = 1
        while (w / (sample * 2) >= maxW * 2) sample *= 2
        return sample
    }

    /* The picture as it is kept, or null when it cannot be read or made, or
       the phone is short of memory. */
    fun encodeOrNull(bytes: ByteArray): ByteArray? = try { encode(bytes) } catch (e: OutOfMemoryError) { null }

    /* Like encodeOrNull, but throws when the phone is short of memory, for
       a caller that can try another time. */
    fun encode(bytes: ByteArray): ByteArray? {
        val maxW = shownWidth()
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        opts.inSampleSize = sampleFor(opts.outWidth, maxW)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?.let { scaled(it, maxW) }
            ?.let { small -> webp(small).also { small.recycle() } }
            ?.takeIf { BitmapFactory.decodeByteArray(it, 0, it.size)?.recycle() != null }
    }

    /* Halved until one more step is less than half: a single larger step
       leaves out pixels. */
    private fun scaled(picture: Bitmap, maxW: Int): Bitmap {
        var bmp = picture
        while (bmp.width > maxW) {
            val (w, h) = fitWidth(bmp.width, bmp.height, maxOf(maxW, (bmp.width + 1) / 2))
            val next = Bitmap.createScaledBitmap(bmp, w, h, true)
            bmp.recycle()
            bmp = next
        }
        return bmp
    }

    private fun webp(bmp: Bitmap): ByteArray? {
        @Suppress("DEPRECATION")
        val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY
        else Bitmap.CompressFormat.WEBP
        val out = ByteArrayOutputStream()
        return if (bmp.compress(format, QUALITY, out)) out.toByteArray() else null
    }

    /* Converts the pictures saved before, removes their copies and hides them
       from the gallery, until one pass has settled every one of them. Closing
       the app in the middle loses nothing: each picture is done by itself, and
       the next start goes on with the rest. */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (!running.compareAndSet(false, true)) return
        scope.launch {
            try {
                convertAll(app)
            } catch (e: Exception) {
                log("could not make the saved pictures smaller (${e.message})")
            } finally {
                running.set(false)
            }
        }
    }

    private fun convertAll(ctx: Context) {
        val folder = ctx.appPrefs.libraryFolder.orEmpty()
        /* raise the number when the pass learns something new to do */
        val done = "$folder 2"
        if (folder.isEmpty() || ctx.appPrefs.getString(DONE_KEY, null) == done) return
        val store = DownloadStore.of(ctx)
        var settled = true
        var before = 0L
        var after = 0L
        var count = 0
        var copies = 0
        val root = Uri.parse(folder)
        val dirs = Saf.childrenOrNull(ctx.contentResolver, root, Saf.rootId(root), includeSize = false)
            ?.mapTo(HashSet()) { it.name }
        /* no answer, or the storage is out of reach: try another time */
        if (dirs.isNullOrEmpty()) return
        /* also where only pictures no longer on record are left */
        for (novel in store.novels(folder)) {
            val dirName = store.dirNameFor(folder, novel.slug)?.takeIf { it in dirs } ?: continue
            val picturesId = ChapterImages.imageDocId(Saf.rootId(root), dirName, "")
            if (Saf.exists(ctx.contentResolver, root, picturesId) &&
                !Saf.hideFromGallery(ctx.contentResolver, root, picturesId, emptySet())
            ) settled = false
        }
        for ((novel, images) in picturesByFolder(store, folder)) {
            val (slug, dirName) = novel
            if (dirName !in dirs) continue
            val picturesId = ChapterImages.imageDocId(Saf.rootId(root), dirName, "")
            /* the other novel's own records may name these files in a way
               that this one's do not show */
            if (dirName != store.dirNameFor(folder, slug) &&
                ReadPictures.isAnothers(store, folder, slug, picturesId)
            ) continue
            try {
                val shelf = ChapterImages.PictureFolder.open(ctx, folder, dirName, slug, make = false)
                if (shelf == null) {
                    if (Saf.exists(ctx.contentResolver, root, picturesId)) settled = false
                    continue
                }
                if (!shelf.hidden) settled = false
                val convert = images.filterNot { it.endsWith(EXT, ignoreCase = true) }.map<String, () -> Unit> { image ->
                    {
                        val made = shelf.convert(image)
                        if (made != null) {
                            moved[made.from] = made.to
                            before += made.before
                            after += made.after
                            count++
                        }
                    }
                }
                if (!inTurns(slug, convert)) settled = false
                /* after the conversion: one cut short leaves the same small
                   picture twice */
                val dropCopies = shelf.sharingAName().map { names ->
                    {
                        shelf.dropCopies(names) { from, to ->
                            moved[from] = to
                            copies++
                        }
                    }
                }
                if (!inTurns(slug, dropCopies)) settled = false
                store.forgetDiskBytes(folder, slug)
            } catch (e: Exception) {
                settled = false
                log("could not look at the pictures of $slug (${e.message})")
            }
        }
        if (count > 0) log("made $count saved picture(s) smaller, ${Storage.format(before)} is now ${Storage.format(after)}")
        if (copies > 0) log("removed $copies extra cop${if (copies == 1) "y" else "ies"} of saved pictures")
        if (settled) ctx.appPrefs.edit().putString(DONE_KEY, done).apply()
    }

    /* Runs each step on the novel's pictures by itself, so others get their
       turn in between. False when some have to be tried another time. */
    private fun inTurns(slug: String, steps: List<() -> Unit>): Boolean {
        var all = true
        for (step in steps) {
            /* a download may be moving its chapters to new names */
            if (DownloadService.isBusy(Ownership.normKey(slug))) return false
            try {
                ReadPictures.withPictures(slug, step)
            } catch (e: Exception) {
                all = false
                log("could not tidy a picture of $slug (${e.message})")
            } catch (e: OutOfMemoryError) {
                all = false
                log("could not tidy a picture of $slug, the phone is short of memory")
            }
        }
        return all
    }

    /* The pictures to look at, by novel and the name of the folder they are
       in. The address a picture was saved at says which folder that is. An
       old row without one goes by the folder on record, and is left alone
       when there is none: a guess can be another novel's folder. */
    private fun picturesByFolder(store: DownloadStore, folder: String): Map<Pair<String, String>, List<String>> =
        store.picturesOnRecord(folder).mapNotNull { (slug, image) ->
            (ChapterImages.novelFolderNameOf(image) ?: store.dirNameFor(folder, slug))?.let { (slug to it) to image }
        }.groupBy({ it.first }, { it.second })

    private fun log(msg: String) = DownloadService.appendLog("image: $msg")
}
