package dev.vtlinh.noveldownloader

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/* Foreground service hosting the download: keeps running with the screen off
   or the app backgrounded, with live progress in a system notification.
   Starting another novel while one is downloading QUEUES it (persisted, so a
   queue survives app restarts); each finished novel starts the next in line.
   Stop cancels the current download AND clears the queue. */
class DownloadService : Service() {

    companion object {
        const val ACTION_STOP = "dev.vtlinh.noveldownloader.STOP"
        private const val CHANNEL = "downloads"
        private const val NOTIF_ID = 1
        private const val PAUSED_NOTIF_ID = 5
        private const val QUEUE_KEY = "downloadQueue"

        val statusFlow = MutableStateFlow("")
        val logFlow = MutableStateFlow<List<String>>(emptyList())
        val runningFlow = MutableStateFlow(false)

        /* Which novels the service is working on, as normalized slug keys:
           the one downloading now and the ones waiting behind it. The library
           and the browser watch these to label their buttons and to refuse a
           second job for a novel that's already spoken for. */
        val activeSlugFlow = MutableStateFlow<String?>(null)
        val queuedSlugsFlow = MutableStateFlow<Set<String>>(emptySet())

        fun isActive(slugKey: String) =
            slugKey.isNotEmpty() && activeSlugFlow.value == slugKey

        fun isQueued(slugKey: String) =
            slugKey.isNotEmpty() && slugKey in queuedSlugsFlow.value

        fun isBusy(slugKey: String) = isActive(slugKey) || isQueued(slugKey)

        @Volatile var engine: DownloadEngine? = null
        @Volatile private var currentUrl: String? = null

        /* Counts download runs, so a run that is unwinding can tell whether it
           still owns the shared flags above. A cancelled run does not stop at
           once — the engine can sit in a socket read until it times out — and
           by then a newer run may have taken over. */
        private val runSeq = java.util.concurrent.atomic.AtomicLong(0)

        /* Held around every transition of the run-ownership flags — the
           start path's take-over and the teardown's release — so neither can
           interleave with the other's half-applied writes. */
        private val runFlags = Any()

        /* The latest run, which the next one waits for. A run cut off by
           onTimeout keeps going until its current request returns, and if that
           request is submitting chapters to translate, a second run on the
           same novel would find no record of it and pay for them again.
           Written on the main thread only. */
        @Volatile private var lastRun: kotlinx.coroutines.Job? = null

        /* Running, or cut off and still finishing its last request.
           runningFlow turns false as soon as the service goes, which is too
           soon for anything that would close the app or touch the novels. */
        fun isBusy() = runningFlow.value || lastRun?.isCompleted == false

        private fun prefs(ctx: android.content.Context) =
            ctx.getSharedPreferences("app", android.content.Context.MODE_PRIVATE)

        private fun queueArr(ctx: android.content.Context): org.json.JSONArray =
            try { org.json.JSONArray(prefs(ctx).getString(QUEUE_KEY, "[]")) } catch (e: Exception) { org.json.JSONArray() }

        fun queueSize(ctx: android.content.Context): Int = queueArr(ctx).length()

        /* mirror the persisted queue into queuedSlugsFlow — called after
           every change to it, and on startup so a queue that outlived the
           process is reflected too */
        private fun publishQueue(ctx: android.content.Context) {
            val arr = queueArr(ctx)
            val out = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val u = arr.optJSONObject(i)?.optString("url") ?: continue
                if (u.isNotEmpty()) out.add(Sites.slugKey(u))
            }
            queuedSlugsFlow.value = out
        }

        /* The queue lives in prefs and is read-modify-written from two
           threads: enqueue on the main thread from onStartCommand, popQueue
           on IO from the download loop. Interleaved, one write lands on top
           of the other — a novel left sitting in the queue with nothing
           running (stuck on "Queued" until the app is backgrounded and
           reopened), or an already-popped one resurrected and downloaded
           twice. Every touch of the queue goes through this. */
        private val queueLock = Any()

        /* What the current run is downloading, in the queue's own form, so it
           can go back there; null once Stop is pressed. Guarded by queueLock,
           and changed together with the queue. */
        private var running: org.json.JSONObject? = null

        private fun queueItem(url: String, translate: Boolean, force: Boolean) =
            org.json.JSONObject().put("url", url)
                .put("translate", translate).put("force", force)

        /* Assigning a StateFlow's value is atomic; reading it, appending, and
           assigning back is not — and this is called from up to fifty fetch
           coroutines at once, plus three at a time from the status sweep. Lost
           lines are only cosmetic, but they are lost precisely when the log is
           busiest, which is when it is being read. */
        fun appendLog(line: String) {
            logFlow.update { (it + line).takeLast(400) }
        }

        /* add a request to the back of the queue; false if that novel is
           already downloading or already waiting */
        private fun enqueue(
            ctx: android.content.Context,
            url: String,
            translate: Boolean,
            force: Boolean,
        ): Boolean = synchronized(queueLock) {
            if (url == currentUrl) return false
            val arr = queueArr(ctx)
            for (i in 0 until arr.length()) {
                if (arr.optJSONObject(i)?.optString("url") == url) return false
            }
            arr.put(queueItem(url, translate, force))
            prefs(ctx).edit().putString(QUEUE_KEY, arr.toString()).apply()
            publishQueue(ctx)
            return true
        }

        private fun popQueue(ctx: android.content.Context): org.json.JSONObject? = synchronized(queueLock) {
            val arr = queueArr(ctx)
            if (arr.length() == 0) return null
            val first = arr.optJSONObject(0) ?: return null
            val rest = org.json.JSONArray()
            for (i in 1 until arr.length()) rest.put(arr.getJSONObject(i))
            prefs(ctx).edit().putString(QUEUE_KEY, rest.toString()).apply()
            publishQueue(ctx)
            return first
        }

        /* back to the FRONT — it was next in line and nothing has run since.
           Never twice: a refused start may be for a novel already waiting. */
        private fun unpopQueue(ctx: android.content.Context, item: org.json.JSONObject) =
            synchronized(queueLock) {
                val arr = queueArr(ctx)
                val out = org.json.JSONArray()
                out.put(item)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)
                        ?.takeIf { it.optString("url") != item.optString("url") }
                        ?.let { out.put(it) }
                }
                prefs(ctx).edit().putString(QUEUE_KEY, out.toString()).apply()
                publishQueue(ctx)
            }

        private fun clearQueue(ctx: android.content.Context) = synchronized(queueLock) {
            prefs(ctx).edit().remove(QUEUE_KEY).apply()
            publishQueue(ctx)
        }

        /* Ask the service to download a novel — the one shape of that
           request, against the one reader of it in onStartCommand. Throws
           whatever startForegroundService throws (from API 31 a start from
           the background is refused); each caller decides what a refusal
           means for it. */
        fun request(
            ctx: android.content.Context,
            url: String,
            tree: String,
            translate: Boolean,
            apiKey: String,
            forceTranslate: Boolean = false,
        ) {
            ctx.startForegroundService(
                Intent(ctx, DownloadService::class.java)
                    .putExtra("url", url)
                    .putExtra("tree", tree)
                    .putExtra("translate", translate)
                    .putExtra("forceTranslate", forceTranslate)
                    .putExtra("apiKey", apiKey),
            )
        }

        /* app came to the foreground with queued novels but no live download
           (e.g. the process died between queue items) → start the next one */
        fun resumeQueueIfNeeded(ctx: android.content.Context) {
            publishQueue(ctx)   // reflect a queue that outlived the process
            if (runningFlow.value) return
            val p = prefs(ctx)
            val tree = p.getString("tree", null) ?: return
            val next = popQueue(ctx) ?: return
            try {
                request(
                    ctx,
                    url = next.optString("url"),
                    tree = tree,
                    translate = next.optBoolean("translate"),
                    apiKey = p.getString("apiKey", "") ?: "",
                    forceTranslate = next.optBoolean("force"),
                )
            } catch (e: Exception) {
                /* Popped, then the start refused — put it back. From API 31 a
                   foreground service cannot be started from the background,
                   and this runs from the teardown of a service the system is
                   destroying: the throw was swallowed by the caller and the
                   novel was simply gone, out of the persisted queue and out
                   of the Library's "Queued" state, with nothing that would
                   ever pick it up again. The queue is the only record. */
                unpopQueue(ctx, next)
                throw e
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastNotify = 0L
    private var closing = false   // guarded by queueLock

    /* Does THIS novel want translating, whatever the app-wide switch says?

       Resolved here rather than at each screen that starts a download: there
       are four of them plus the persisted queue, which carries the switch's
       value from whenever the novel was queued, and a per-novel setting only
       some of them consulted would be a setting that worked or not depending
       on where you tapped Download. */
    private fun translateFor(tree: String, url: String, appWide: Boolean): Boolean = try {
        val slug = Sites.forUrl(url)?.normalize(url)?.second
        if (slug == null) appWide
        else DownloadStore.of(applicationContext).translateFor(tree, slug, appWide)
    } catch (e: Exception) {
        /* The fallback direction is the expensive one when the switch is on —
           a stored "never" missed here spends money — so a failure to read it
           at least says so. */
        appendLog("Could not read this novel's translate setting — using the app-wide switch (${e.message})")
        appWide
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            synchronized(queueLock) {
                clearQueue(this)   // Stop means everything, not just the current novel
                running = null
            }
            engine?.stop()
            statusFlow.value = "Stopping…"
            return START_NOT_STICKY
        }
        val url = intent?.getStringExtra("url")
        val tree = intent?.getStringExtra("tree")
        val translate = intent?.getBooleanExtra("translate", false) ?: false
        val forceTranslate = intent?.getBooleanExtra("forceTranslate", false) ?: false
        val apiKey = intent?.getStringExtra("apiKey") ?: ""
        if (url == null || tree == null) return START_NOT_STICKY

        val item = queueItem(url, translate, forceTranslate)

        /* A download is already running → line this novel up next.

           Decided and acted on under `runFlags`, the same lock the teardown
           holds. The old shape read `runningFlow` here and took over with a
           `startForeground` a few lines later, while the teardown's guard was
           a bare `runSeq.get() == myRun` check followed by seven writes — so
           a start landing in the microseconds after the teardown's first
           write (`runningFlow = false`) could pass this test, start its
           foreground, and then have the STILL-RUNNING teardown remove that
           notification and null its engine: a live download with no Stop
           button and no foreground protection, the exact failure the guard
           was written to prevent. The lock makes take-over atomic: whichever
           side enters first, the other sees a consistent world. */
        val myRun = synchronized(runFlags) {
            if (runningFlow.value) {
                if (enqueue(this, url, translate, forceTranslate)) {
                    appendLog("Queued next: $url")
                    maybeNotify(statusFlow.value, 0, 0)   // refresh the "+N queued" hint
                }
                return START_NOT_STICKY
            }
            createChannel()
            try {
                startForeground(NOTIF_ID, buildNotification("Starting…", 0, 0))
            } catch (e: IllegalStateException) {
                /* Refused: Android's time for background downloads is used up
                   until the app is opened (see onTimeout). Uncaught, this
                   closes the whole app, reading aloud included. */
                unpopQueue(this, item)
                appendLog("Waiting until Novels is opened: $url")
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            getSystemService(NotificationManager::class.java).cancel(PAUSED_NOTIF_ID)
            synchronized(queueLock) {
                running = item
                closing = false
            }
            /* before the wait below, so a second tap can't queue it too */
            currentUrl = url
            activeSlugFlow.value = Sites.slugKey(url)
            runningFlow.value = true
            engine = null   // Stop is for this run, not one still unwinding
            /* Keep earlier lines — Logs and Slack image traces live in
               the same buffer. A wipe made a new download look like the
               only thing that had ever run. */
            /* Which run this is. The flags below are static, and a cancelled
               run does not stop instantly — the engine can be parked in a
               socket read for up to the 30s timeout. By the time it unwinds,
               a NEW service instance may have started the next novel, and
               clearing the flags then would strand that one. Only the newest
               run may clear them. */
            runSeq.incrementAndGet()
        }
        val previous = lastRun

        /* non-null copies for the coroutine — the null-check smart cast on
           url/tree doesn't carry into the lambda */
        val firstUrl: String = url
        val treePath: String = tree
        lastRun = scope.launch {
            var curUrl = firstUrl
            var curTranslate = translate
            var curForce = forceTranslate
            var curKey = apiKey
            try {
            previous?.join()
            /* Stop was pressed during that wait */
            val stopped = synchronized(queueLock) { running == null }
            if (stopped) statusFlow.value = "Stopped."
            while (!stopped) {
                currentUrl = curUrl
                appendLog("— $curUrl —")
                activeSlugFlow.value = Sites.slugKey(curUrl)
                val eng = DownloadEngine(
                    applicationContext,
                    log = { line -> appendLog(line) },
                    status = { s ->
                        statusFlow.value = s
                        maybeNotify(s, 0, 0)
                    },
                    progress = { done, total -> maybeNotify(statusFlow.value, done, total) },
                )
                engine = eng
                /* The per-novel override yields to `force`: that flag only
                   exists on the "already in English — translate anyway?"
                   dialog, which is the user answering THIS download in the
                   moment. The stored setting is the older instruction, and
                   letting it win made the dialog's answer silently do
                   nothing. */
                val doTranslate =
                    if (curForce) curTranslate else translateFor(treePath, curUrl, curTranslate)
                try {
                    eng.run(curUrl, Uri.parse(treePath), doTranslate, curKey, curForce)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    /* The service is going away. Cancellation is an Exception,
                       so the catch below would swallow it and the loop would
                       carry straight on popping the queue — every novel in it
                       failing instantly against the dead job, which drained
                       the whole persisted queue in a burst of ERROR lines.
                       Leave the queue alone; the next foreground resumes it. */
                    throw e
                } catch (e: Exception) {
                    appendLog("ERROR: ${e.message}")
                    statusFlow.value = "Error: ${e.message}"
                }
                /* New chapters may have filled a hole auto-generate was
                   waiting on. Picture work shares this process. */
                try { ImageService.startIfNeeded(applicationContext) } catch (e: Exception) {}
                /* next in line — unless the user pressed Stop (which also
                   cleared the queue) */
                val next = synchronized(queueLock) {
                    if (closing || runSeq.get() != myRun) null
                    else (if (eng.stopRequested) null else popQueue(applicationContext))
                        .also { running = it }
                }
                if (next == null) break
                val p = prefs(applicationContext)
                curUrl = next.optString("url")
                curTranslate = next.optBoolean("translate")
                curForce = next.optBoolean("force")
                curKey = p.getString("apiKey", "") ?: ""
            }
            } finally {
                /* Must run even when the loop leaves by cancellation. Skipping
                   it left activeSlugFlow pinned to the interrupted novel, and
                   that flag is what the whole app reads as "this one is
                   already being downloaded" — so the Library showed it stuck
                   on "Downloading…", the Browser refused to start it, and the
                   status sweep skipped it, until some OTHER download happened
                   to reassign the flag. The novel you were downloading became
                   the one novel you could not download.

                   ...but only if we are still the current run. A cancelled
                   run can take until the socket timeout to unwind, by which
                   point a newer one may own these. Checked and acted on under
                   `runFlags`, the lock the start path holds too — the bare
                   check-then-act let a start slip in after our first write
                   and then had us remove ITS foreground state. */
                val stillOurs = synchronized(runFlags) {
                    if (runSeq.get() == myRun) {
                        currentUrl = null
                        activeSlugFlow.value = null
                        runningFlow.value = false
                        engine = null
                        /* Drop OUR foreground state here, before handing off.
                           Doing it after resumeQueueIfNeeded meant the next
                           run could already have called startForeground — and
                           this then removed ITS notification and dropped the
                           service out of the foreground, leaving a live
                           download running unprotected with no Stop action,
                           which stopSelfResult does not undo. */
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        true
                    } else {
                        false
                    }
                }
                /* a novel marked as read while it was downloading */
                if (stillOurs) ReadPictures.start(applicationContext)
                /* A service being taken down leaves the queue for the next time
                   the app is opened. */
                if (stillOurs && !synchronized(queueLock) { closing }) {
                    /* Anything queued while we were winding down was accepted
                       on the strength of runningFlow, which stays true from
                       the moment Stop is pressed until the engine unwinds —
                       but a stopped run refuses to pop the queue, so that
                       novel sat there with nothing running: its button stuck
                       on "Queued", no Stop button, and only backgrounding the
                       app would ever drain it. Kick it off ourselves. Outside
                       the lock: it start()s a service, and holding `runFlags`
                       across that invites a deadlock with the start path. */
                    try { resumeQueueIfNeeded(applicationContext) } catch (e: Exception) {}
                }
            }
            /* Pass the start id. A plain stopSelf() tears the service down
               even if a new download arrived while we were finishing — that
               one would clear `engine` (killing its Stop button), take away
               its notification, and leave it running unprotected in a service
               the system has already destroyed. With the id, a later start
               cancels the stop. */
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    /* From Android 15 downloads get six hours in the background, counted
       afresh whenever the app is opened. Then the service has a few seconds to
       stop or the app is closed. The novel goes back to the front of the
       queue, which carries on the next time the app is opened. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        close()
        statusFlow.value = "Paused"
        appendLog("Paused by Android after 6 hours in the background")
        if (queueSize(this) > 0) notifyPaused()
        stopSelf()
    }

    /* No more novels from this service, and the one it was on goes back to the
       queue. Once: onTimeout is followed by onDestroy. */
    private fun close() = synchronized(queueLock) {
        if (!closing) running?.let { unpopQueue(this, it) }
        closing = true
    }

    /* the scope outlives onStartCommand, so a destroyed service must not
       leave a download running with nothing tracking it */
    override fun onDestroy() {
        super.onDestroy()
        close()
        /* Unconditional. Guarding on !runningFlow.value cancelled only when
           the loop had already finished and there was nothing left to cancel,
           skipping the exact case worth handling: destroyed while a download
           is live, which leaves it fetching with no foreground protection and
           no way for the user to stop it. On a normal finish the children are
           already done, so this is a no-op there. */
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancelChildren()
        runningFlow.value = false
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notifyPaused() {
        getSystemService(NotificationManager::class.java).notify(
            PAUSED_NOTIF_ID,
            NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Downloads paused")
                .setContentText("Open Novels to carry on.")
                .setContentIntent(openIntent())
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun openIntent(): PendingIntent = PendingIntent.getActivity(
        this, 1,
        Intent(this, NovelListActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private fun maybeNotify(text: String, done: Int, total: Int) {
        /* A chapter fetch is a blocking call, so progress keeps being reported
           for up to a read timeout after the service is gone — and posting
           then re-created the notification AFTER stopForeground removed it.
           That copy is ongoing, so it cannot be swiped away, and its Stop
           button reaches a null engine and does nothing: an undismissable
           progress bar for a download nothing is running. */
        if (!runningFlow.value) return
        val now = System.currentTimeMillis()
        if (now - lastNotify < 500) return
        lastNotify = now
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification(text, done, total))
    }

    private fun buildNotification(text: String, done: Int, total: Int): android.app.Notification {
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, DownloadService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val queued = queueSize(this)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Novel Downloader")
            .setContentText(if (queued > 0) "$text  (+$queued queued)" else text)
            .setContentIntent(openIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "Stop", stopIntent)
        if (total > 0) b.setProgress(total, done, false)
        return b.build()
    }
}
