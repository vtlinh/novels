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
        /* passes are incremental, so a converging job needs one or two —
           this is the backstop for one that never will */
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
            val p = ctx.getSharedPreferences("app", Context.MODE_PRIVATE)
            if (p.getBoolean("compressJobActive", false) && p.getString("tree", null) != null) {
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

        val prefs = getSharedPreferences("app", Context.MODE_PRIVATE)
        val treeStr = prefs.getString("tree", null)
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
            val cr = contentResolver
            val treeUri = Uri.parse(treeStr)
            try {
                previous?.join()
                /* A pass that reports "changed" without the directory actually
                   changing never converges, and this loop has no delay and
                   holds a foreground service — so a single file the provider
                   refuses to delete would re-walk every novel folder over SAF
                   forever, wiping the cached listings on each lap. The passes
                   themselves are incremental, so a real job needs one or two;
                   anything past this is the stuck case, and stopping leaves
                   the work to resume on the next launch. */
                var passes = 0
                var converged = false
                while (passes < MAX_PASSES) {
                    passes++
                    /* Not while a download is writing into the same folders.
                       Both passes create and delete the same names, and with
                       compression off this one can rewrite a chapter that was
                       just downloaded from an older .gz. The job stays marked
                       active, so it picks up again on the next app start. */
                    if (closing || DownloadService.isBusy()) break
                    val target = prefs.getBoolean("compressNovels", true)
                    var changedAny = false
                    /* OUR novels' folders, not every directory in the tree.
                       The tree is whatever folder the user picked, which can
                       be a shared one they keep other things in — and the pass
                       rewrites and deletes files inside each directory it
                       visits. The per-file guards mean it only ever touched a
                       file named exactly like a chapter, but the user's own
                       "Chapter 1.txt" in their own folder is not ours to gzip,
                       and the half-written sweep runs on the whole listing.
                       An empty owned set is "no novels on record", not a
                       licence to walk everything: ownedDirNames already
                       guesses a directory for each registered novel, so the
                       only empty case left is documents-only (or a query
                       failure, which must not be treated as empty). */
                    val owned = try {
                        DownloadStore.of(this@CompressService).ownedDirNames(treeStr)
                    } catch (e: Exception) {
                        /* A failed query is not "no novels". Standing aside
                           keeps the job flag set so the next start retries. */
                        break
                    }
                    val allDirs = try {
                        Saf.children(cr, treeUri, Saf.rootId(treeUri), includeSize = false)
                    } catch (e: Exception) {
                        emptyList()
                    }
                    val dirs = allDirs.filter {
                        it.isDir && CompressWalk.includeNovelDir(it.name, owned)
                    }
                    var aborted = false
                    var novelsChanged = false
                    for (d in dirs) {
                        /* Per folder, not just per pass: a pass is a walk of
                           the whole library over SAF, so a download starting
                           part-way through wasn't stood aside for at all. */
                        if (closing || DownloadService.isBusy()) { aborted = true; break }
                        val cur = prefs.getBoolean("compressNovels", true)
                        val changed = try {
                            if (cur) Zips.compressDir(cr, treeUri, d)
                            else Zips.uncompressDir(cr, treeUri, d)
                        } catch (e: Exception) {
                            false
                        }
                        if (changed) {
                            changedAny = true
                            novelsChanged = true
                            try {
                                DownloadStore.of(this@CompressService)
                                    .forgetDiskBytesForDir(treeStr, d.name)
                            } catch (e: Exception) {}
                        }
                    }
                    /* pasted documents, same setting, their own folder. Not
                       mixed into the novel walk: that walk's empty-set
                       fallback used to visit every directory, and a chapter-
                       shaped filename in documents/ would have been rewritten
                       as if it were a novel. isStoreDir, not isReservedDir:
                       the latter also matches Android's Documents folder in
                       a shared tree, and gzipping that deletes the user's
                       own .txt files. */
                    if (!aborted) {
                        for (d in allDirs.filter { it.isDir && Documents.isStoreDir(it.name) }) {
                            if (closing || DownloadService.isBusy()) { aborted = true; break }
                            val cur = prefs.getBoolean("compressNovels", true)
                            val changed = try {
                                if (cur) {
                                    Zips.compressDir(
                                        cr, treeUri, d,
                                        ours = Documents::isPlain,
                                        includeTranslated = false,
                                    )
                                } else {
                                    Zips.uncompressDir(
                                        cr, treeUri, d,
                                        ours = Documents::isPlain,
                                        includeTranslated = false,
                                    )
                                }
                            } catch (e: Exception) {
                                false
                            }
                            if (changed) changedAny = true
                        }
                    }
                    /* refs changed shape (txt <-> gz) → the cached chapter
                       listings are stale across the library */
                    if (novelsChanged) {
                        try {
                            DownloadStore.of(this@CompressService).clearAllChapterLists(treeStr)
                        } catch (e: Exception) {}
                    }
                    /* converged: a whole pass changed nothing and the target
                       held steady across it → every novel already matches */
                    /* A pass cut short mid-library has NOT converged, whatever
                       it managed to change. Standing aside for a download on
                       the second of sixty novels left the other fifty-eight
                       unconverted and then cleared the resume flag, so nothing
                       ever picked the job back up — the library stayed half
                       compressed until the user toggled the setting again. */
                    if (aborted) break
                    if (!changedAny && prefs.getBoolean("compressNovels", true) == target) {
                        converged = true
                        break
                    }
                }
                /* Only a finished job clears the flag. Standing aside for a
                   download, or hitting the pass cap, means there is still work
                   to do — clearing it there would strand the library
                   half-compressed with nothing to resume it. */
                if (converged) prefs.edit().putBoolean("compressJobActive", false).apply()
            } catch (e: Exception) {
                /* Silent, but the flag STAYS. The comment here said "an
                   interrupted pass just resumes on the next app start
                   (resumeIfNeeded)" while the line below cleared the one flag
                   resumeIfNeeded gates on — so the one exit that is by
                   definition unfinished was the only one that guaranteed
                   nothing would ever pick the job up. Every other path is
                   careful about this; this one contradicted itself. */
            } finally {
                /* once closing, onDestroy cleared it, and it may be the next
                   pass's by now */
                if (!closing) runningFlow.value = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                /* stopSelfResult, not stopSelf. A start that lands between the
                   flag going false and this line passes the "already running"
                   check above, takes the foreground and launches a second
                   pass — and a bare stopSelf then destroys the service out
                   from under it: no notification, no foreground protection,
                   and the flag left true so the NEXT start returns early
                   without ever calling startForeground. Comparing start ids
                   makes the teardown apply only to our own start. */
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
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
