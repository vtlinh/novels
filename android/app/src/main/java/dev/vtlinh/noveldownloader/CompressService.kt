package dev.vtlinh.noveldownloader

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/* Foreground service that brings every downloaded novel into line with the
   "Compress my novels" setting: per-chapter gzip when on, plain files when off.
   It reads the target fresh for each novel, so flipping the setting mid-run
   stops the current direction and applies the new one after the current novel
   (kept atomic so nothing is left half-done). A full pass that changes nothing
   means everything matches → done. The "job active" flag is persisted, so a
   run interrupted by an app kill resumes on next start; every per-chapter
   step is idempotent, so resuming never leaves partial or orphaned files. */
class CompressService : Service() {

    companion object {
        /* fresh channel id: importance can't be changed on an existing
           channel, and this one must be MIN so the pass runs invisibly */
        private const val CHANNEL = "storage_bg"
        private const val NOTIF_ID = 3
        /* A job needs one or two. This stops one that never settles, such as
           a file the provider will not delete, from walking the library for
           ever; the next app start tries again. */
        private const val MAX_PASSES = 8

        val runningFlow = MutableStateFlow(false)

        /* The latest pass, which the next one waits for: a service taken down
           mid-pass finishes the folder it is on, and two passes must never
           rewrite the same folder. Written on the main thread only. */
        @Volatile private var lastRun: kotlinx.coroutines.Job? = null

        fun isBusy() = runningFlow.value || lastRun?.isCompleted == false

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, CompressService::class.java))
        }

        /* resume an unfinished run on app start */
        fun resumeIfNeeded(ctx: Context) {
            val p = ctx.appPrefs
            if (p.getBoolean("compressJobActive", false) && p.libraryFolder != null) {
                start(ctx)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var closing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        /* already running → the in-flight pass will pick up the new target */
        if (runningFlow.value) return START_NOT_STICKY

        val prefs = appPrefs
        val treeStr = prefs.libraryFolder
        if (treeStr == null) {
            prefs.edit().putBoolean("compressJobActive", false).apply()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        createChannel()
        prefs.edit().putBoolean("compressJobActive", true).apply()
        try {
            startForeground(NOTIF_ID, buildNotification())
        } catch (e: IllegalStateException) {
            /* refused, as in DownloadService: the flag brings it back */
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        runningFlow.value = true

        val previous = lastRun
        lastRun = scope.launch {
            try {
                previous?.join()
                var left = MAX_PASSES
                var pass = Pass.CHANGED
                while (pass == Pass.CHANGED && left-- > 0) pass = convertAll(treeStr)
                /* Only a finished job clears the flag: anything else still
                   has work to do, and the next app start resumes it. */
                if (pass == Pass.SETTLED) prefs.edit().putBoolean("compressJobActive", false).apply()
            } catch (e: Exception) {
                /* silent: the flag stays, so the next app start resumes */
            } finally {
                /* once closing, onDestroy cleared it, and it may be the next
                   pass's by now */
                if (!closing) runningFlow.value = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                /* not stopSelf: a start that lands after the flag went false
                   has taken the foreground for its own pass, and must not be
                   destroyed by this one */
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    /* SETTLED: every folder was looked at and already matches the setting.
       CHANGED: something was rewritten, so look once more.
       UNFINISHED: stood aside for a download, or a folder would not list. */
    private enum class Pass { SETTLED, CHANGED, UNFINISHED }

    /* One walk of the library. Never while a download is writing into the
       same folders: both create and delete the same names. Asked per folder,
       since a walk is long and a download can start part-way through. */
    private fun convertAll(treeStr: String): Pass {
        val cr = contentResolver
        val treeUri = Uri.parse(treeStr)
        val store = DownloadStore.of(this)
        val target = Compression.enabled(this)
        /* OUR novels' folders, not every directory in the tree: it can be a
           shared folder, and the user's own "Chapter 1.txt" in a folder of
           theirs is not ours to gzip. Then pasted documents, by isStoreDir
           and not isReservedDir, which also matches Android's Documents
           folder and would gzip the user's own .txt files there. */
        val owned = store.ownedDirNames(treeStr)
        val dirs = Saf.children(cr, treeUri, Saf.rootId(treeUri), includeSize = false).filter { it.isDir }
        val (novels, others) = dirs.partition { CompressWalk.includeNovelDir(it.name, owned) }
        val documents = others.filter { Documents.isStoreDir(it.name) }

        var stoodAside = false
        var unread = false
        var changed = false
        var stale = false   // what is stored about the files may no longer hold
        fun convert(d: Saf.Entry, ours: (String) -> Boolean, isNovel: Boolean) {
            if (closing || DownloadService.isBusy()) stoodAside = true
            if (stoodAside) return
            val convertDir = if (Compression.enabled(this)) Zips::compressDir else Zips::uncompressDir
            val rewrote = try {
                convertDir(cr, treeUri, d, ours, isNovel)
            } catch (e: Exception) {
                /* translated/ would not open, say, with the folder above it
                   already rewritten */
                unread = true
                null
            }
            if (rewrote == false) return
            if (rewrote == true) changed = true
            stale = true
            if (isNovel) store.forgetDiskBytesForDir(treeStr, d.name)
        }
        for (d in novels) convert(d, ChapterName.RE::matches, isNovel = true)
        /* refs changed shape (txt <-> gz), so the cached chapter listings are
           stale across the library */
        if (stale) store.clearAllChapterLists(treeStr)
        for (d in documents) convert(d, Documents::isPlain, isNovel = false)
        return when {
            stoodAside -> Pass.UNFINISHED
            changed || Compression.enabled(this) != target -> Pass.CHANGED
            unread -> Pass.UNFINISHED
            else -> Pass.SETTLED
        }
    }

    /* The scope outlives onStartCommand, exactly as DownloadService's does.
       Without this a destroyed service left the pass gzipping, rewriting and
       deleting files across the whole library over SAF with no foreground
       protection and nothing tracking it — and the per-chapter steps are
       idempotent, so there is nothing to lose by stopping: the flag stays set
       and the next app start resumes it. */
    override fun onDestroy() {
        super.onDestroy()
        closing = true   // a pass is one long blocking walk: cancelling alone doesn't end it
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancelChildren()
        runningFlow.value = false
    }

    /* Android's limit on background work, see DownloadService.onTimeout. The
       flag stays set, so the next app start carries on. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            /* MIN importance: no status-bar icon, silently collapsed at the
               bottom of the shade — the pass is invisible in normal use */
            NotificationChannel(CHANNEL, "Storage", NotificationManager.IMPORTANCE_MIN),
        )
    }

    /* one static notification for the whole run (a foreground service must
       post one) — no per-novel progress, nothing to watch */
    private fun buildNotification(): android.app.Notification {
        val openIntent = PendingIntent.getActivity(
            this, 4,
            Intent(this, SettingsActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentTitle("Optimizing storage")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }
}
