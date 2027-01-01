package dev.vtlinh.noveldownloader

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/* Automatic library status check, same lifecycle as the self-updater:
   ProcessLifecycleOwner.onStart (any screen) decides whether enough days
   have passed, then runs the same NovelCheck.sweep the Library's Check
   button uses. The interval lives in Settings — 0 means never. */
object StatusAutoCheck {

    const val DAYS_KEY = "statusCheckDays"
    private const val DOWNLOAD_ALL_KEY = "autoDownloadAll"
    private const val LAST_KEY = "lastStatusAutoCheck"
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val RETRY_MS = 60L * 60 * 1000

    private val running = AtomicBoolean(false)

    fun isRunning(): Boolean = running.get()

    /* 0 = never; 1..7 = minimum days since the last auto sweep. */
    fun days(context: Context): Int =
        context.appPrefs.getInt(DAYS_KEY, 0).coerceIn(0, 7)

    fun setDays(context: Context, days: Int) {
        context.appPrefs.edit().putInt(DAYS_KEY, days.coerceIn(0, 7)).apply()
    }

    /* "Download new chapters of every novel" — on, a check fetches whatever
       it finds missing in ANY novel, as if each had its own auto-download
       ticked; off, only the novels that do. */
    fun downloadAll(context: Context): Boolean =
        context.appPrefs.getBoolean(DOWNLOAD_ALL_KEY, false)

    fun setDownloadAll(context: Context, on: Boolean) {
        context.appPrefs.edit().putBoolean(DOWNLOAD_ALL_KEY, on).apply()
    }

    /* Remember that a status sweep just ran (manual or automatic), so the
       next foreground auto-check waits the configured minimum days, or an
       hour when this one reached no site. */
    fun markChecked(context: Context, reachedNothing: Boolean = false) {
        val now = System.currentTimeMillis()
        val at = if (reachedNothing) retryStamp(now, days(context)) else now
        context.appPrefs.edit().putLong(LAST_KEY, at).apply()
    }

    internal fun due(now: Long, last: Long, days: Int): Boolean =
        days > 0 && (last <= 0L || now - last >= days * DAY_MS)

    /* Runs whenever the app is brought to the foreground. Skips when the
       setting is Never, when the last auto sweep was too recent, when no
       download folder is set, or when a sweep is already in flight. */
    fun autoCheck(context: Context, scope: kotlinx.coroutines.CoroutineScope) {
        val days = days(context)
        val prefs = context.appPrefs
        val folder = prefs.libraryFolder ?: return
        val now = System.currentTimeMillis()
        if (!due(now, prefs.getLong(LAST_KEY, 0L), days)) return
        if (!running.compareAndSet(false, true)) return
        /* Stamp at the start so a long sweep (or a crash mid-way) doesn't
           restart on every foreground until it finishes — same idea as
           Updater's in-memory lastAutoCheck, persisted across process death. */
        markChecked(context)
        val app = context.applicationContext
        scope.launch {
            try {
                if (runSweep(app, folder)) markChecked(app, reachedNothing = true)
            } finally {
                running.set(false)
            }
        }
    }

    /* The time to record for a sweep that reached no site, so the next one
       is due in an hour: opened once on a train, the app would otherwise wait
       out its whole interval, up to a week, having checked nothing. */
    internal fun retryStamp(now: Long, days: Int): Long = now - days * DAY_MS + RETRY_MS

    /* true when no site could be reached at all */
    private suspend fun runSweep(context: Context, folder: String): Boolean {
        val store = DownloadStore.of(context)
        val targets = withContext(Dispatchers.IO) {
            try {
                targets(context, store, folder)
            } catch (e: Exception) {
                DownloadService.appendLog(
                    "Automatic status check couldn't read the library — ${e.message}",
                )
                emptyList()
            }
        }
        if (targets.isEmpty()) return false
        DownloadService.appendLog(
            "Automatic status check — ${targets.size} novel(s).",
        )
        val result = NovelCheck.sweep(context, NovelCheck.engine(context), store, folder, targets)
        DownloadService.appendLog(
            "Automatic status check finished (${result.asked} novel(s))." + result.downloads(),
        )
        return result.reachedNothing
    }

    /* The novels the Library's Check button would visit. Garbage-marked
       novels stay out. Built from the registry only — the
       Library's one-time folder scan still belongs to that screen. */
    private fun targets(
        context: Context,
        store: DownloadStore,
        folder: String,
    ): List<NovelCheck.Target> {
        val garbage = Garbage.all(context.appPrefs)
        val out = ArrayList<NovelCheck.Target>()
        for (rec in store.novels(folder)) {
            if (Ownership.normKey(rec.slug) in garbage) continue
            val local = NovelCheck.localCount(store, folder, rec)
            if (!NovelCheck.due(context, store, folder, rec, local)) continue
            val display = Extractor.stripAuthor(
                store.getTitle(folder, rec.slug) ?: rec.title.ifEmpty { rec.slug },
                rec.author,
            )
            out.add(NovelCheck.Target(rec, display, local))
        }
        return out
    }
}
