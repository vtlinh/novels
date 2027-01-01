package dev.vtlinh.noveldownloader

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/* Checking ONE novel against its site, and acting on the answer.

   Two screens ask for this now — the Library's sweep over everything, and the
   per-novel settings screen's "Check for new chapters" — and what they have to
   do is identical and not obvious: try the recorded URL before the guesses,
   make a guess prove it is the same novel, stop asking other hosts when the
   listing came back with a hole in it, and write the result without letting a
   locked database take the app down. Every one of those rules is a defect that
   was fixed once already. A second copy of them on the settings screen would
   be a second chance to get them wrong. The foreground auto-check
   (StatusAutoCheck) reuses the same sweep. */
object NovelCheck {

    /* Novels a check is running on RIGHT NOW, keyed like DownloadService's
       busy set. checkStatus renames files by listing position and deletes
       what the listing doesn't name; two of those interleaving on one folder
       renumber it against each other. The engine's own isBusy re-ask guards
       check-vs-download — this guards check-vs-check, which became reachable
       the moment the settings screen got its own Check button alongside the
       Library's sweep. */
    private val checking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /* so a screen can tell "a check refused to stack" apart from "the site
       would not answer" — the two deserve different messages */
    fun isChecking(slug: String): Boolean = Ownership.normKey(slug) in checking

    /* any check at all, whichever screen asked for it */
    fun anyRunning(): Boolean = StatusAutoCheck.isRunning() || checking.isNotEmpty()

    /* Chapters of this novel on this device.

       The cached resolved listing when there is one — it is a real directory
       read and the only count that sees compressed chapters. The index and the
       one-time folder scan are the fallback for a novel that has never been
       listed. NOT the maximum of all three: that can only ever go up, so a
       chapter the dedupe removed stayed in the count for good. */
    fun localCount(store: DownloadStore, folder: String, rec: NovelRec): Int {
        val listCount = try { store.chapterListCount(folder, rec.slug) } catch (e: Exception) { 0 }
        if (listCount > 0) return listCount
        val dbCount = try { store.chapterCount(folder, rec.slug) } catch (e: Exception) { 0 }
        return maxOf(dbCount, rec.diskCount)
    }

    /* What a check found. `missing` is how many listed chapters are not here —
       what an auto-download would fetch. */
    class Result(
        val url: String,
        val total: Int,
        val complete: Boolean,
        val missing: Int,
    )

    /* The hosts to try for a novel whose recorded URL doesn't answer. These
       sites move between domains, and a novel whose recorded host stops
       serving it was otherwise never checked again — on this sweep or any
       future one — with nothing said about why.

       Only the recorded site's own hosts. Another site carrying the same book
       under the same slug passes the title check, and recording its URL
       re-downloads the whole novel from it next run: its chapter paths differ,
       so every file reads as holding the wrong page and is replaced. */
    internal fun candidates(url: String, slug: String): List<String> {
        if (ImportedBook.fromFile(url)) return emptyList()
        val site = Sites.forUrl(url)
        val guesses = listOf(
            "https://truyenfull.today/$slug/",
            "https://novelfull.com/$slug.html",
            "https://truyenfull.live/$slug/",
        ).filter { url.isEmpty() || Sites.forUrl(it) === site }
        return (url.ifEmpty { null }?.let { listOf(it) }.orEmpty() + guesses).distinct()
    }

    /* Check one novel and record what came back. Null means no host answered
       for it (or the listing had a hole in it and the check refused to act).

       `display` is the title the caller is showing, used only to make a
       GUESSED url prove it is this novel: the slug is not proof — for a
       folder-scanned row it is derived from the folder NAME, and these sites
       tell same-titled books apart with a numeric suffix. */
    suspend fun one(
        context: Context,
        engine: DownloadEngine,
        store: DownloadStore,
        folder: String,
        rec: NovelRec,
        display: String,
        local: Int,
    ): Result? {
        val key = Ownership.normKey(rec.slug)
        if (!checking.add(key)) return null   // a check is already on it — skip, don't stack
        try {
            return oneExclusive(context, engine, store, folder, rec, display, local)
        } finally {
            checking.remove(key)
        }
    }

    private suspend fun oneExclusive(
        context: Context,
        engine: DownloadEngine,
        store: DownloadStore,
        folder: String,
        rec: NovelRec,
        display: String,
        local: Int,
    ): Result? {
        /* The listing as we last read it, by position. Built here rather than
           inside the engine because it is a database read and the engine's
           resumed check has to be given something it can compare against
           without knowing where it came from. */
        val recorded = try {
            Resume.recordedListing(
                store.getChapterOrder(folder, rec.slug),
                store.fileUrls(folder, rec.slug),
            )
        } catch (e: Exception) { emptyList() }
        val point = rec.resume
        /* a resumed read leaves the files alone, so it would never tell apart
           those without a page */
        val headings = headingsUntried(context, store, folder, rec.slug, local)
        if (point != null && rec.url.isNotEmpty() && !headings &&
            Resume.mayResume(point, recorded.size, rec.total, local, rec.complete)
        ) {
            val res = try {
                engine.checkStatusFrom(rec.url, folder, point, recorded)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { null }
            /* Null is "that didn't work out" — the point no longer describes
               this site's listing, or the join disagreed. Fall through and
               read the whole thing, which is what the resumed read exists to
               avoid but is always the correct answer. */
            if (res != null) return save(store, folder, rec, display, rec.url, res, local)
        }
        for (u in candidates(rec.url, rec.slug)) {
            val res = try {
                engine.checkStatus(
                    u, folder,
                    expectTitle = if (u == rec.url) null else rec.title.ifEmpty { display },
                    /* a finished novel is visited for its order or its older
                       files, never to lose a chapter */
                    keepDelisted = rec.complete,
                )
            } catch (e: DownloadEngine.CannotAct) {
                /* The check refused to act, mostly for a hole in the listing.
                   Asking the site's OTHER host next is the one thing that must
                   not happen: its chapter URLs are different, so every recorded
                   page reads as unlisted against it and the deletion this
                   refusal exists to prevent happens anyway. */
                return null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { null } ?: continue
            val saved = save(store, folder, rec, display, u, res, local)
            if (headings && hasUntold(store, folder, rec.slug, localCount(store, folder, rec))) {
                val key = HEADINGS_TRIED + rec.slug
                val tries = if (res.filesTold) HEADING_TRIES else context.appPrefs.getInt(key, 0) + 1
                context.appPrefs.edit().putInt(key, tries).apply()
            }
            return saved
        }
        return null
    }

    /* Write the check's findings. Guarded as a whole: these run off the main
       thread inside a sweep with no handler, and one bad write took the whole
       app down mid-check instead of costing one novel its update. */
    private fun save(
        store: DownloadStore,
        folder: String,
        rec: NovelRec,
        display: String,
        url: String,
        res: DownloadEngine.SiteStatus,
        local: Int,
    ): Result {
        val missing = res.missing ?: maxOf(0, res.total - local)
        val complete = res.completed && missing == 0
        try {
            /* deleted while its page was being read: saving would bring it back */
            if (rec.url.isNotEmpty() && store.novel(folder, rec.slug) == null) return Result(url, res.total, complete, 0)
            /* record the URL that answered, so the next sweep doesn't start by
               asking the host that no longer has it */
            if (url != rec.url) store.recordNovelUrl(folder, rec.slug, url, display, 0L)
            res.info.save(store, folder, rec.slug)
            /* index the site's chapter order for the reader — skipped when
               already indexed and unchanged */
            if (store.chapterOrderCount(folder, rec.slug) != res.total) {
                store.setChapterOrder(folder, rec.slug, List(res.total, ChapterName::at))
            }
            store.updateNovelCheck(folder, rec.slug, res.total, complete)
        } catch (e: Exception) {
            DownloadService.appendLog("Could not save the check for $display — ${e.message}")
        }
        return Result(url, res.total, complete, missing)
    }

    /* One novel the Library (or auto-check) wants visited. `display` is the
       title shown to the user; `local` is chapters already on this device. */
    class Target(
        val rec: NovelRec,
        val display: String,
        val local: Int,
    )

    /* What a sweep finished with — how many novels were asked, whether no
       site answered at all, which URLs should be fetched (auto-download),
       and how many of those starts the service actually accepted. */
    class SweepResult(
        val asked: Int,
        val reachedNothing: Boolean,
        val fetchUrls: List<String>,
        val started: Int,
    ) {
        /* What came of the downloads, to follow the sentence that says the
           check is over. From the background a service start is refused, and
           saying so beats reporting downloads that never began. */
        fun downloads(): String = when {
            reachedNothing -> " No site could be reached — check the connection and try again."
            fetchUrls.isEmpty() -> ""
            started == fetchUrls.size -> " Downloading $started with missing chapters."
            else -> " $started of ${fetchUrls.size} downloads started" +
                " — the rest were refused; open the app and check again."
        }
    }

    /* An engine for checking only: what it has to say goes to Logs, such as
       which listed links carry no chapter number and can never be
       downloaded. */
    fun engine(context: Context) = DownloadEngine(context, DownloadService::appendLog, {}, { _, _ -> })

    /* Whether a sweep should visit this novel. Skips only one that is
       genuinely done: the site has finished it AND every chapter is here.
       The stored flag alone isn't that, since it can be set on a novel still
       missing chapters. One whose chapter order was never indexed is visited
       regardless, so the reader gets its ordering, and so is one with files
       that have no page on record, which the check tells apart by their
       headings, once: one it cannot tell apart would be visited for good.

       A busy novel is left to its download: a check renames and dedupes, and
       two passes would be moving the same files. */
    fun due(context: Context, store: DownloadStore, folder: String, rec: NovelRec, local: Int): Boolean =
        !ImportedBook.fromFile(rec.url) &&
            !DownloadService.isBusy(Ownership.normKey(rec.slug)) &&
            (!LibraryRow.settled(rec.complete, rec.total, local) ||
                store.chapterOrderCount(folder, rec.slug) == 0 || headingsUntried(context, store, folder, rec.slug, local))

    /* a new key whenever more headings can be told apart than before, last after v1.53.41 */
    const val HEADINGS_TRIED = "headingsTold:"

    /* how often a novel whose files could not be opened is visited for them */
    private const val HEADING_TRIES = 3

    private fun headingsUntried(context: Context, store: DownloadStore, folder: String, slug: String, local: Int) =
        context.appPrefs.getInt(HEADINGS_TRIED + slug, 0) < HEADING_TRIES && hasUntold(store, folder, slug, local)

    /* files with no page on record, or that the index does not hold at all */
    private fun hasUntold(store: DownloadStore, folder: String, slug: String, local: Int) =
        store.hasUnlinked(folder, slug) || store.locatedCount(folder, slug) < local

    /* Visit every target, up to three at a time, and queue a download for
       each novel whose setting says to fetch what is missing — the moment
       its own check ends, not after the whole sweep: a sweep over a slow or
       rate-limited site runs for many minutes, and nothing was downloading
       meanwhile.

       Novels set to download (their own box or the app-wide switch) that
       are already known to be missing chapters are checked FIRST, so their
       downloads start before the rest of the library is asked about new
       chapters. They are still checked rather than queued blind: the check
       is what moves a novel to its site's other host when the recorded one
       stops answering, and what refuses to act on a listing with a hole in
       it.

       Starting a download mid-sweep is safe because the sweep visits each
       novel once: the check that renames and dedupes a novel's files has
       already finished with it, and every later turn asks again whether a
       novel is busy before touching it. The download and the checks still
       share each site's pace, so this adds no requests per second. */
    suspend fun sweep(
        context: Context,
        engine: DownloadEngine,
        store: DownloadStore,
        folder: String,
        targets: List<Target>,
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
    ): SweepResult {
        if (targets.isEmpty()) return SweepResult(0, false, emptyList(), 0)
        val all = StatusAutoCheck.downloadAll(context)
        val ordered = targets.sortedByDescending { (all || it.rec.autoDownload) && it.rec.total > it.local }
        val done = AtomicInteger(0)
        val started = AtomicInteger(0)
        val fetch = java.util.Collections.synchronizedList(ArrayList<String>())
        withContext(Dispatchers.IO) {
            OldFormats.countingAfter(context, store, folder) {
                coroutineScope {
                    val sem = Semaphore(3)
                    for (row in ordered) {
                        launch {
                            sem.withPermit {
                                /* The busy test at snapshot time is not enough:
                                   this sweep runs three wide for minutes, and
                                   a download started after it began gets its
                                   files renamed and deduped out from under the
                                   write. Ask again when this novel's turn
                                   actually comes. */
                                val res = if (DownloadService.isBusy(Ownership.normKey(row.rec.slug))) null
                                else one(context, engine, store, folder, row.rec, row.display, row.local)
                                if (res != null && res.missing > 0) {
                                    if (wantsDownload(context, store, folder, row)) {
                                        fetch.add(res.url)
                                        if (startDownload(context, res.url)) {
                                            started.incrementAndGet()
                                            DownloadService.appendLog(
                                                "↓ ${row.display}: downloading ${res.missing} missing chapter(s)",
                                            )
                                        }
                                    } else {
                                        /* said, not silent: the Library shows the
                                           gap, and Logs is where the reader looks
                                           for why nothing fetched it */
                                        DownloadService.appendLog(
                                            "${row.display}: ${res.missing} chapter(s) missing — turn on" +
                                                " auto-download for it or in Settings," +
                                                " or use Download in the Library",
                                        )
                                    }
                                }
                                onProgress(done.incrementAndGet(), targets.size)
                            }
                        }
                    }
                }
            }
        }
        return SweepResult(targets.size, engine.reachedNothing, fetch.toList(), started.get())
    }

    /* The settings as they are NOW, not as they were when the sweep
       snapshotted its targets — the busy test got a re-ask for the same
       reason, and a sweep runs for minutes: un-ticking auto-download mid-sweep
       must stick, because with translation pinned on it is money. Either the
       app-wide switch or the novel's own box is enough, and neither for a
       novel deleted or marked as garbage meanwhile. */
    private fun wantsDownload(context: Context, store: DownloadStore, folder: String, row: Target): Boolean = try {
        val now = store.novel(folder, row.rec.slug)
        now != null && !Garbage.isMarked(context.appPrefs, Ownership.normKey(row.rec.slug)) &&
            (now.autoDownload || StatusAutoCheck.downloadAll(context))
    } catch (e: Exception) { false }

    /* Queue this novel for download. The service lines it up behind whatever
       is already running, so calling this for several novels in a sweep just
       fills the queue.

       False when the START ITSELF was refused, which the caller must say
       rather than reporting success: from API 31 a foreground service cannot
       be started while the app is in the background, and a check long enough
       to background the app during is exactly when this fires — the screen
       then said "downloading" over a download that never began. */
    fun startDownload(context: Context, url: String): Boolean {
        val p = context.appPrefs
        val tree = p.libraryFolder ?: return false
        return try {
            DownloadService.request(
                context,
                url = url,
                tree = tree,
                /* the app-wide switch; the service asks the novel's own
                   setting whether to follow it — see DownloadStore.translateFor */
                translate = p.getBoolean("translate", false),
            )
            true
        } catch (e: Exception) {
            DownloadService.appendLog("Could not start the download — ${e.message}")
            false
        }
    }
}
