package dev.vtlinh.noveldownloader

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.IOException

/* One chapter image: post {hash}.txt, record that Slack thread on
   the chapter row, poll that thread for {hash}.png, and save the
   disk path on the same row. The reader trusts those columns — it
   does not walk scenes/. A stored thread is how we look up a
   missing png without listing the Slack channel. The thread is
   dropped only when Slack says that post is gone, when the png
   is saved and the disk path is set, or when the chapter is posted
   again. Every pass looks again until ASK_AGAIN_MS after the chapter was
   posted, and until then it is never posted again: each post is a
   picture paid for. A network or service error is not a look.

   Auto-generate: Settings can turn this on for the whole library,
   with a minimum star rating, or for only the novel currently
   being read. That novel is the one the reader has open, or,
   once the reader has been left, the one most recently read
   aloud. A novel's own switch, when on, always includes that book
   and uses its Every / Starting from. A novel marked as read never
   gets automatic pictures: marking it removes the ones it had (see
   ReadPictures). The app
   posts chapter N ≥ from where (N − from) is a multiple of every
   (chapter 1 standing in for chapter 0 when from is 0) — and, once
   the novel is marked complete, its last 5 chapters too — at most
   one chapter per the wait in Settings, including while it is
   reading aloud in the background. A post does not wait for that
   png before the next one is due. With the reading option on, the
   novel being read is tried first. Otherwise novels are tried in
   last-read order, the book most recently read aloud first. The
   next due chapter that is not on disk yet is skipped until it
   arrives — later due chapters are not pulled forward. A chapter
   before the one last read aloud is not posted automatically, since it has
   been read. A picture already asked for is paid for, so it is still
   fetched, wherever the reading has got to. */
object ChapterImages {

    /* The owner's own Slack task makes the pictures still missing for posts up to
       30 days old. The day on top keeps the app from asking again while
       that task may still be at work on the post. */
    const val ASK_AGAIN_MS = 31L * 24L * 60L * 60L * 1000L
    /* How much longer a post waits when Slack did not tell all about its
       files: the picture may be one of them. Not for ever, as Slack may
       never tell. */
    const val HALF_READ_MS = 7L * 24L * 60L * 60L * 1000L
    const val AUTO_EVERY_DEFAULT = 20
    const val AUTO_FROM_DEFAULT = 0
    const val AUTO_MIN_STARS_DEFAULT = 7
    const val AUTO_GAP_MINUTES_DEFAULT = 30
    const val AUTO_GAP_MINUTES_MIN = 1
    const val AUTO_GAP_MINUTES_MAX = 24 * 60
    const val AUTO_GAP_MS = AUTO_GAP_MINUTES_DEFAULT * 60L * 1000L
    const val GLOBAL_ON_KEY = "autoImageGlobal"
    const val GLOBAL_EVERY_KEY = "autoImageGlobalEvery"
    const val GLOBAL_FROM_KEY = "autoImageGlobalFrom"
    const val GLOBAL_GAP_MINUTES_KEY = "autoImageGapMinutes"
    const val GLOBAL_MIN_STARS_KEY = "autoImageMinStars"
    const val GLOBAL_READING_KEY = "autoImageReadingOnly"
    /* The reader writes this while it is open and clears it on Back.
       The library resumes a session from the same marker. */
    const val LAST_READING_KEY = "lastReading"
    private const val AUTO_LAST_KEY = "autoImageLastAt"
    const val CAPTION_LOOKED_PREFIX = "imgCaptionLooked:"
    /* Guards the stored caption-look sets and every use of captionSaves. */
    private val captionLookedLock = Any()
    private val requestLocks = KeyedLocks()

    /* Around the check for a chapter's picture and the save of a new one:
       the reader's wait and the background pass can both be handed the
       same png, and would write it twice. Nothing under it waits for Slack. */
    private val saveLocks = KeyedLocks()
    /* Polls and auto posts must outlive the chapter list: opening the
       reader finishes that screen and would cancel a lifecycle-scoped
       wait. The process-wide loop owns each look; this scope is only
       the short adopt-on-open pass. */
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /* the background loop is only sitting out the gap between two pictures */
    @Volatile var waitingForNext = false
        private set
    /* Cuts the loop's sleep short. The sleep is up to a day long, and
       turning automatic pictures on while it ran did nothing until it
       ended, though Settings says the first picture is asked for right
       away. Waking early cannot post early: the pass still checks the
       gap since the last automatic post. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /* A finished novel always gets pictures for its ending, whatever
       Every / Starting from say. */
    const val FINISHED_LAST = 5

    fun lastCount(complete: Boolean): Int = if (complete) FINISHED_LAST else 0

    /* The `count` highest-numbered chapters, lowest of them first. */
    fun lastChapters(chapters: List<String>, count: Int): List<String> {
        if (count < 1) return emptyList()
        val byNum = sortedMapOf<Int, String>()
        for (chapter in chapters) {
            val n = Scenes.chapterNumber(chapter) ?: continue
            if (n !in byNum) byNum[n] = chapter
        }
        return byNum.values.toList().takeLast(count)
    }

    /* Every chapter auto-generate wants a picture for: the cadence,
       plus the last `last` chapters. */
    fun dueChapters(chapters: List<String>, from: Int, every: Int, last: Int = 0): List<String> {
        val tail = lastChapters(chapters, last).toSet()
        return chapters.filter { ch ->
            if (ch in tail) return@filter true
            val n = Scenes.chapterNumber(ch) ?: return@filter false
            due(n, from, every)
        }
    }

    /* Newest lastRead first. Never-read (0) falls to the end.
       Equal times keep a stable slug order. */
    fun <T> byLastRead(
        items: List<T>,
        lastReadOf: (T) -> Long,
        tieOf: (T) -> String = { "" },
    ): List<T> =
        items.sortedWith(compareByDescending(lastReadOf).thenBy(tieOf))

    /* The novel the reading option follows. The one open in the
       reader wins, even before read-aloud has started. Once that
       session is gone, it is the novel most recently read aloud.
       Never-read (lastRead 0) is not a fallback. Equal times keep
       the slug that sorts first, the same tie the pass already
       uses. An empty library list means the list was not loaded,
       so the open novel is trusted. */
    fun currentSlug(opened: String?, lastReads: Map<String, Long>): String? {
        val open = opened?.takeIf { it.isNotEmpty() }
        if (open != null && (lastReads.isEmpty() || open in lastReads)) return open
        var best: String? = null
        var bestAt = 0L
        for ((slug, at) in lastReads) {
            if (slug.isEmpty() || at <= 0L) continue
            val prev = best
            if (prev == null || at > bestAt || (at == bestAt && slug < prev)) {
                best = slug
                bestAt = at
            }
        }
        return best
    }

    /* Slug of the novel whose reader is open, from the session
       marker. A document is not a novel. Empty once the reader
       has been left. */
    fun openedSlug(raw: String?): String? {
        val marker = try { JSONObject(raw.orEmpty()) } catch (e: Exception) { return null }
        if (marker.optBoolean(Documents.EXTRA_DOCUMENT)) return null
        return marker.optString("slug").ifEmpty { null }
    }

    /* `slug` moves to the front. A miss, or a slug already first,
       leaves the list as it was. */
    fun <T> pinFirst(items: List<T>, slug: String?, slugOf: (T) -> String): List<T> {
        if (slug.isNullOrEmpty() || items.size < 2) return items
        val i = items.indexOfFirst { slugOf(it) == slug }
        if (i <= 0) return items
        val out = ArrayList<T>(items.size)
        out.add(items[i])
        for (n in items.indices) if (n != i) out.add(items[n])
        return out
    }

    /* First due chapter that is actually on disk, walking from, from+every,
       from+2*every (from 0 starts at chapter 1). A hole — Starting from 21 when only 1–20 are
       downloaded, or chapter 1 missing while 21 is present — waits
       rather than jumping ahead. Then the last `last` chapters. A hole
       does not hold those back: they are only asked for a finished
       novel with every chapter on disk, where a hole is a number the
       site skipped, not a chapter still on its way. Chapters numbered
       below `readingAt`, the one last read aloud, are passed over, there
       or not. skip is "already has a picture / already posted / already tried". */
    fun nextDueName(
        chapters: List<String>,
        from: Int,
        every: Int,
        last: Int = 0,
        readingAt: Int = 0,
        skip: (chapter: String) -> Boolean,
    ): String? {
        val byNum = LinkedHashMap<Int, String>()
        var maxN = 0
        for (chapter in chapters) {
            val n = Scenes.chapterNumber(chapter) ?: continue
            if (n !in byNum) byNum[n] = chapter
            if (n > maxN) maxN = n
        }
        if (every >= 1 && from >= 0) {
            var n = firstDue(from)
            while (n < readingAt) n = dueAfter(n, from, every)
            while (n <= maxN) {
                val chapter = byNum[n] ?: break
                if (!skip(chapter)) return chapter
                n = dueAfter(n, from, every)
            }
        }
        for (chapter in lastChapters(chapters, last)) {
            if ((Scenes.chapterNumber(chapter) ?: 0) >= readingAt && !skip(chapter)) return chapter
        }
        return null
    }

    private fun log(msg: String) {
        DownloadService.appendLog("image: $msg")
    }

    /* Logs screen. A download in flight owns statusFlow, so do
       not overwrite that. */
    private fun report(msg: String) {
        log(msg)
        if (!DownloadService.runningFlow.value) {
            DownloadService.statusFlow.value = msg
        }
    }

    /* Novel folder + chapter number — what a person reading Logs
       can match to the book they opened. */
    fun describe(novel: String, chapter: String): String {
        val book = novel.trim().ifEmpty { "This novel" }
        val n = Scenes.chapterNumber(chapter)
        if (n != null) return "$book, chapter $n"
        val stem = Scenes.chapterStem(chapter).trim()
        return if (stem.isNotEmpty()) "$book, $stem" else book
    }

    fun sizeLabel(bytes: Int): String {
        if (bytes < 1024) return "$bytes B"
        val kb = (bytes + 512) / 1024
        if (kb < 1024) return "$kb KB"
        val tenths = (bytes * 10L + 512L * 1024L) / (1024L * 1024L)
        val whole = tenths / 10
        val frac = tenths % 10
        return if (frac == 0L) "$whole MB" else "$whole.$frac MB"
    }

    fun waitLabel(ms: Long): String {
        val dayMs = 24L * 60L * 60_000L
        if (ms >= dayMs) {
            val days = ((ms + 12L * 60L * 60_000L) / dayMs).coerceAtLeast(1L)
            return if (days == 1L) "about 1 day" else "about $days days"
        }
        if (ms >= 60L * 60_000L) {
            val hours = ((ms + 30L * 60_000L) / (60L * 60_000L)).coerceAtLeast(1L)
            return if (hours == 1L) "about 1 hour" else "about $hours hours"
        }
        val min = ((ms + 30_000L) / 60_000L).coerceAtLeast(1L)
        return if (min == 1L) "about 1 minute" else "about $min minutes"
    }

    fun slackLookLine(novel: String, count: Int): String {
        val book = novel.trim().ifEmpty { "this novel" }
        return "Checking Slack for pictures already made for $book — ${countLabel(count)}"
    }

    fun slackResultLine(novel: String, saved: Int, missing: Int): String {
        val book = novel.trim().ifEmpty { "This novel" }
        return when {
            saved <= 0 && missing <= 0 -> "$book: nothing to check on Slack"
            saved <= 0 -> "$book: Slack has no picture yet for ${countLabel(missing)}"
            missing <= 0 -> "$book: Slack already had pictures for ${countLabel(saved)} — saved"
            else -> "$book: saved ${countLabel(saved)} from Slack; ${countLabel(missing)} still have none"
        }
    }

    private fun countLabel(n: Int) = if (n == 1) "1 chapter" else "$n chapters"

    /* `overduePost` is the time of a post that got no picture in time. Each
       one allows one more try, so the mark of the try before does not
       count against it. */
    fun autoTriedKey(slug: String, chapter: String, overduePost: Long? = null) =
        "imgAuto:$slug:$chapter" + if (overduePost == null) "" else ":$overduePost"

    /* Whether a chapter posted then may be posted again. */
    fun overdue(postedAt: Long, now: Long = System.currentTimeMillis()) =
        now - postedAt >= ASK_AGAIN_MS

    /* When a chapter was last posted, null when it never was. A thread's
       name is the time of its post, in seconds. That also dates a post the
       app has no record of making, such as another phone's. */
    fun lastPosted(askedAt: Long?, threads: Collection<String>): Long? =
        (threads.mapNotNull(::threadTime) + listOfNotNull(askedAt)).maxOrNull()

    private fun threadTime(ts: String): Long? = SlackPosts.secondsOf(ts)?.times(1000L)

    /* What one look in Slack means for a chapter. */
    enum class Look(val mayPost: Boolean = false) {
        SAVED, WAITING, GONE(mayPost = true), NOT_POSTED(mayPost = true), OVERDUE(mayPost = true),
    }

    /* `onDisk` is a chapter that has its picture already, so at most its
       description is missing. `askedAt` is when the picture was last asked
       for, null when there is no record of it. "No png" is not "nothing
       posted" — Chapter 374 was posted twice after a look at Slack's file list
       missed the first upload. */
    fun lookOf(
        found: SlackPoster.Existing,
        onDisk: Boolean,
        askedAt: Long?,
        now: Long = System.currentTimeMillis(),
    ): Look {
        val posted = lastPosted(askedAt, found.threads)
        return when {
            found.png != null || onDisk -> Look.SAVED
            found.threadsGone -> Look.GONE
            posted == null -> Look.NOT_POSTED
            overdue(posted, if (found.complete) now else now - HALF_READ_MS) -> Look.OVERDUE
            else -> Look.WAITING
        }
    }

    /* Chapter N is due when it is at or after `from` and lands on the
       every-th step from there. From 0 there is no chapter 0, so
       chapter 1 stands in for it: defaults (from 0, every 20) → 1, 20,
       40; from 1 → 1, 21, 41. */
    fun due(n: Int, from: Int, every: Int): Boolean {
        if (every < 1 || from < 0 || n < 1) return false
        if (from == 0 && n == 1) return true
        if (n < from) return false
        return (n - from) % every == 0
    }

    private fun firstDue(from: Int): Int = if (from == 0) 1 else from

    private fun dueAfter(n: Int, from: Int, every: Int): Int =
        if (n < from) from else from + ((n - from) / every + 1) * every

    fun autoEnabledKey(slug: String) = "autoImage:$slug"
    fun autoEveryKey(slug: String) = "autoImageEvery:$slug"
    fun autoFromKey(slug: String) = "autoImageFrom:$slug"

    fun clampGapMinutes(minutes: Int): Int =
        minutes.coerceIn(AUTO_GAP_MINUTES_MIN, AUTO_GAP_MINUTES_MAX)

    fun gapMs(minutes: Int): Long =
        clampGapMinutes(minutes) * 60L * 1000L

    /* First auto post is immediate. After that, the wait in Settings
       from the last auto start. lastAt 0 means never. */
    fun autoReady(
        lastAt: Long,
        now: Long = System.currentTimeMillis(),
        gapMs: Long = AUTO_GAP_MS,
    ): Boolean = lastAt <= 0L || now - lastAt >= gapMs

    fun autoWaitMs(
        lastAt: Long,
        now: Long = System.currentTimeMillis(),
        gapMs: Long = AUTO_GAP_MS,
    ): Long = if (lastAt <= 0L) 0L else (lastAt + gapMs - now).coerceAtLeast(0L)

    /* 0 means the loop can stop. While pictures are still due or
       Slack still owes a png, keep looking — do not sit in
       waitForImage, and do not exit just because this pass posted
       nothing. */
    fun backgroundWaitMs(
        hasWork: Boolean,
        posted: Boolean,
        lastAt: Long,
        now: Long = System.currentTimeMillis(),
        gapMs: Long = AUTO_GAP_MS,
    ): Long {
        if (!hasWork) return 0L
        if (posted) return gapMs
        val left = autoWaitMs(lastAt, now, gapMs)
        return if (left > 0L) left else gapMs
    }

    fun autoEnabled(ctx: Context, slug: String): Boolean =
        ctx.appPrefs.getBoolean(autoEnabledKey(slug), false)

    fun autoEvery(ctx: Context, slug: String): Int =
        ctx.appPrefs.getInt(autoEveryKey(slug), AUTO_EVERY_DEFAULT).coerceAtLeast(1)

    fun autoFrom(ctx: Context, slug: String): Int =
        ctx.appPrefs.getInt(autoFromKey(slug), AUTO_FROM_DEFAULT).coerceAtLeast(0)

    fun setAuto(ctx: Context, slug: String, enabled: Boolean, every: Int, from: Int) {
        if (slug.isEmpty()) return
        val wasOn = autoEnabled(ctx, slug)
        ctx.appPrefs.edit()
            .putBoolean(autoEnabledKey(slug), enabled)
            .putInt(autoEveryKey(slug), every.coerceAtLeast(1))
            .putInt(autoFromKey(slug), from.coerceAtLeast(0))
            .commit()
        if (enabled && !wasOn) wake.trySend(Unit)
        if (enabled) ImageService.start(ctx) else ImageService.startIfNeeded(ctx)
    }

    const val READ_PREFIX = "novelRead:"
    fun readKey(slug: String) = READ_PREFIX + slug

    fun novelRead(prefs: SharedPreferences, slug: String): Boolean =
        slug.isNotEmpty() && prefs.getBoolean(readKey(slug), false)

    fun novelRead(ctx: Context, slug: String): Boolean =
        novelRead(ctx.appPrefs, slug)

    data class AutoCadence(val every: Int, val from: Int)

    /* Never for a novel marked as read. Otherwise a novel switch that
       is on always wins. The reading option includes only the novel
       currently being read, and ignores the library switch and the
       star floor. Otherwise the library switch applies, then the
       star floor. */
    fun autoApplies(
        novelOn: Boolean,
        globalOn: Boolean,
        stars: Int,
        minStars: Int,
        read: Boolean,
        current: Boolean = false,
        readingOnly: Boolean = false,
    ): Boolean {
        if (read) return false
        if (novelOn) return true
        if (readingOnly) return current
        if (!globalOn) return false
        return stars >= minStars.coerceAtLeast(0)
    }

    fun autoCadence(
        novelOn: Boolean,
        novelEvery: Int,
        novelFrom: Int,
        globalEvery: Int,
        globalFrom: Int,
    ): AutoCadence =
        if (novelOn) AutoCadence(novelEvery.coerceAtLeast(1), novelFrom.coerceAtLeast(0))
        else AutoCadence(globalEvery.coerceAtLeast(1), globalFrom.coerceAtLeast(0))

    fun globalEnabled(ctx: Context): Boolean =
        ctx.appPrefs.getBoolean(GLOBAL_ON_KEY, false)

    fun globalEvery(ctx: Context): Int =
        ctx.appPrefs.getInt(GLOBAL_EVERY_KEY, AUTO_EVERY_DEFAULT).coerceAtLeast(1)

    fun globalFrom(ctx: Context): Int =
        ctx.appPrefs.getInt(GLOBAL_FROM_KEY, AUTO_FROM_DEFAULT).coerceAtLeast(0)

    fun minStars(ctx: Context): Int =
        ctx.appPrefs.getInt(GLOBAL_MIN_STARS_KEY, AUTO_MIN_STARS_DEFAULT)
            .coerceIn(0, NovelRating.MAX)

    fun readingOnly(ctx: Context): Boolean =
        ctx.appPrefs.getBoolean(GLOBAL_READING_KEY, false)

    fun globalGapMinutes(ctx: Context): Int =
        clampGapMinutes(
            ctx.appPrefs.getInt(GLOBAL_GAP_MINUTES_KEY, AUTO_GAP_MINUTES_DEFAULT),
        )

    private fun autoGapMs(ctx: Context): Long = gapMs(globalGapMinutes(ctx))

    fun setGlobal(
        ctx: Context,
        enabled: Boolean,
        every: Int,
        from: Int,
        minStars: Int,
        readingOnly: Boolean,
        gapMinutes: Int,
    ) {
        val wasOn = globalEnabled(ctx) || readingOnly(ctx)
        val oldGap = globalGapMinutes(ctx)
        ctx.appPrefs.edit()
            .putBoolean(GLOBAL_ON_KEY, enabled)
            .putInt(GLOBAL_EVERY_KEY, every.coerceAtLeast(1))
            .putInt(GLOBAL_FROM_KEY, from.coerceAtLeast(0))
            .putInt(GLOBAL_MIN_STARS_KEY, minStars.coerceIn(0, NovelRating.MAX))
            .putBoolean(GLOBAL_READING_KEY, readingOnly)
            .putInt(GLOBAL_GAP_MINUTES_KEY, clampGapMinutes(gapMinutes))
            .commit()
        /* The loop's sleep is measured from the gap, so a new gap
           wakes it to measure again. */
        val nowOn = enabled || readingOnly
        if ((nowOn && !wasOn) || clampGapMinutes(gapMinutes) != oldGap) wake.trySend(Unit)
        if (nowOn) ImageService.start(ctx) else ImageService.startIfNeeded(ctx)
    }

    /* The novels automatic pictures apply to, in the order they are asked
       for: the one being read first when that option is on, then the most
       recently read. */
    private fun autoNovels(ctx: Context): List<NovelRec> {
        val prefs = ctx.appPrefs
        val folder = prefs.libraryFolder.orEmpty()
        if (folder.isEmpty()) return emptyList()
        val recs = try { DownloadStore.of(ctx).novels(folder) } catch (e: Exception) { return emptyList() }
        val reading = if (!readingOnly(ctx)) null else currentSlug(
            openedSlug(prefs.getString(LAST_READING_KEY, null)),
            recs.associate { it.slug to it.lastRead },
        )
        val on = recs.filter { rec ->
            autoApplies(
                novelOn = autoEnabled(ctx, rec.slug),
                globalOn = globalEnabled(ctx),
                stars = NovelRating.effective(prefs, rec),
                minStars = minStars(ctx),
                read = novelRead(prefs, rec.slug),
                current = rec.slug == reading,
                readingOnly = readingOnly(ctx),
            )
        }
        return pinFirst(byLastRead(on, { it.lastRead }, { it.slug }), reading) { it.slug }
    }

    private fun cadenceFor(ctx: Context, slug: String): AutoCadence =
        autoCadence(
            novelOn = autoEnabled(ctx, slug),
            novelEvery = autoEvery(ctx, slug),
            novelFrom = autoFrom(ctx, slug),
            globalEvery = globalEvery(ctx),
            globalFrom = globalFrom(ctx),
        )

    /* The Slack bot token and channel from Settings, trimmed; null
       when either is missing. */
    fun slackCredentials(ctx: Context): Pair<String, String>? {
        val prefs = ctx.appPrefs
        val token = (prefs.getString("slackBotToken", "") ?: "").trim()
        val channel = (prefs.getString("slackChannelId", "") ?: "").trim()
        if (token.isEmpty() || channel.isEmpty()) return null
        return token to channel
    }

    private fun slackReady(ctx: Context): Boolean = slackCredentials(ctx) != null

    private fun slackPoster(ctx: Context): SlackPoster? =
        slackCredentials(ctx)?.let { (token, channel) ->
            SlackPoster(token, channel, File(ctx.noBackupFilesDir, "slack-posts"))
        }

    /* Files what Slack already has for these chapters. One chapter at a
       time, each picture saved before the next is fetched: a long novel's
       pictures do not fit in memory together. Chapters with no thread on
       record share one reading of the channel (SlackPoster.readPosts). */
    private fun adoptFromSlack(slack: SlackPoster, novel: Novel, chapters: List<String>) {
        val ctx = novel.ctx
        val slug = novel.slug
        val savesBefore = captionSaveCount()
        val looked = captionLooked(ctx, slug)
        val due = chapters.distinct().filter { chapter ->
            if (chapter.isEmpty() || !ReadPictures.allowed(ctx, slug, chapter)) return@filter false
            val image = linkedImage(ctx, novel.folder, slug, chapter)
            image == null || captionLookDue(chapter, image, linkedAlt(ctx, novel.folder, slug, chapter), looked)
        }
        if (due.isEmpty()) return
        report(slackLookLine(novel.dirName, due.size))
        var saved = 0
        var missing = 0
        for (chapter in due) {
            val ask = Ask(novel, chapter)
            val image = ask.image
            val (hash, found) = try {
                val reqs = ask.reqs
                val hash = ask.hash(reqs) ?: continue
                hash to slack.findExisting(hash, ask.threads(reqs))
            } catch (e: Exception) {
                report("${ask.where} — could not read Slack (${e.message})")
                if (slackOutOfReach(e) || SlackPoster.readDenied(e)) return
                missing++
                continue
            }
            var saveFailed = false
            try {
                /* marked as read while Slack was answering */
                if (!ReadPictures.saveIfAllowed(ctx, slug, chapter) { ask.settle(hash, found) }) continue
            } catch (e: Exception) {
                report("${ask.where} — could not save the picture Slack already had (${e.message})")
                saveFailed = true
            }
            if (found.png != null && !saveFailed) saved++ else missing++
            if (image != null && captionLookSpent(found, saveFailed)) {
                markCaptionLooked(ctx, slug, chapter, image, savesBefore)
            }
        }
        report(slackResultLine(novel.dirName, saved, missing))
    }

    private fun captionLookedKey(slug: String) = CAPTION_LOOKED_PREFIX + slug

    private fun captionLooked(ctx: Context, slug: String): Set<String> =
        ctx.appPrefs.getStringSet(captionLookedKey(slug), null) ?: emptySet()

    /* autoSweep, the background pass and resumeWaitingNow can each be
       mid-pass on the same novel; writing back the set read at the
       start of the pass dropped the other pass's marks. So the stored
       set is read again under the lock, and `change` turns it into the
       new set; it is written only when that differs. */
    private fun updateCaptionLooked(ctx: Context, slug: String, change: (Set<String>) -> Set<String>) {
        synchronized(captionLookedLock) {
            val looked = captionLooked(ctx, slug)
            val next = change(looked)
            if (next == looked) return
            ctx.appPrefs.edit()
                .putStringSet(captionLookedKey(slug), next)
                .apply()
        }
    }

    /* Every use is guarded by captionLookedLock. */
    private val captionSaves = CaptionSaves()

    private fun captionSaveCount(): Long = synchronized(captionLookedLock) { captionSaves.count() }

    /* `savesBefore` is captionSaveCount() from the start of the pass. */
    private fun markCaptionLooked(ctx: Context, slug: String, chapter: String, image: String, savesBefore: Long) {
        updateCaptionLooked(ctx, slug) { looked ->
            if (captionSaves.savedAfter(slug, chapter, savesBefore)) looked
            else looked + captionLookEntry(chapter, image)
        }
    }

    /* A new png for `chapter` usually takes its old picture's file
       name (Scenes.freeImageName), so its entry would read as already
       looked and the new picture would never get its own look. Every
       save of a new png therefore forgets the chapter's looks. */
    private fun forgetCaptionLooks(ctx: Context, slug: String, chapter: String) {
        /* Not redundant with the lock updateCaptionLooked takes: the
           stamp is captionSaves state, which only this lock guards, and
           holding it across the drop too keeps stamp and drop one step,
           so no pass's mark lands between them. */
        synchronized(captionLookedLock) {
            captionSaves.recordSave(slug, chapter)
            updateCaptionLooked(ctx, slug) { dropCaptionLooks(it, chapter) }
        }
    }

    /* The same picture in a smaller file has had its look. */
    private fun keepCaptionLooks(ctx: Context, slug: String, oldName: String, newName: String) =
        updateCaptionLooked(ctx, slug) { renameCaptionLooks(it, oldName, newName) }

    private fun markAutoTried(ctx: Context, key: String) {
        ctx.appPrefs.edit().putBoolean(key, true).apply()
    }

    private fun autoLastAt(ctx: Context): Long =
        ctx.appPrefs.getLong(AUTO_LAST_KEY, 0L)

    private fun markAutoLast(ctx: Context, at: Long = System.currentTimeMillis()) {
        ctx.appPrefs.edit()
            .putLong(AUTO_LAST_KEY, at).apply()
    }

    /* Chapters with a saved picture and no caption, in `chapters`'
       order — worth a Slack look for the description. One query for
       the whole novel, not two per chapter. */
    private fun blankCaptions(
        ctx: Context,
        folder: String,
        slug: String,
        chapters: List<String>,
    ): List<String> {
        if (folder.isEmpty() || slug.isEmpty()) return emptyList()
        val linked = try { DownloadStore.of(ctx).linkedImagesAndAlts(folder, slug) } catch (e: Exception) {
            emptyMap()
        }
        return blankCaptions(chapters, linked, captionLooked(ctx, slug))
    }

    /* `linked` is chapter file name to (image, alt), rows with an
       image only. `looked` is the novel's spent caption looks. */
    fun blankCaptions(
        chapters: List<String>,
        linked: Map<String, Pair<String, String>>,
        looked: Set<String>,
    ): List<String> = chapters.filter { ch ->
        val row = linked[ch]
        ch.isNotEmpty() && row != null && captionLookDue(ch, row.first, row.second, looked)
    }

    /* Opening a novel (list or reader) asks Slack for pictures that
       are already there, including a description on a png we already
       saved with a blank caption. Auto-generate itself runs in this
       process, across every novel that has it on, last-read first —
       so reading aloud with the screen off does not stop it, and
       opening a less-recent book does not jump the queue. */
    fun autoSweep(
        ctx: Context,
        folder: String,
        dirName: String,
        slug: String,
        chapters: List<String>,
    ) {
        if (slug.isEmpty() || folder.isEmpty() || dirName.isEmpty()) return
        val app = ctx.applicationContext
        val slack = slackPoster(app) ?: return
        work.launch {
            val novel = Novel(app, folder, dirName, slug)
            adoptDue(slack, novel, chapters, autoNovels(app).firstOrNull { it.slug == slug })
            ImageService.startIfNeeded(app)
        }
    }

    /* `auto` is the novel when automatic pictures apply to it, and then
       the chapters they are due for are looked up as well. */
    private fun adoptDue(slack: SlackPoster, novel: Novel, chapters: List<String>, auto: NovelRec?) {
        val due = if (auto == null) emptyList() else {
            val (every, from) = cadenceFor(novel.ctx, novel.slug)
            dueChapters(chapters, from, every, lastCount(auto.complete))
        }
        adoptFromSlack(slack, novel, due + blankCaptions(novel.ctx, novel.folder, novel.slug, chapters))
    }

    /* Slack is set and there is either a waiting download or at least
       one novel auto-generate applies to (its own switch, the novel
       being read, or the library switch plus filters). The loop uses
       this to decide whether to start; a pass that finds nothing left
       to post or fetch is the end of this run. */
    fun hasBackgroundWork(ctx: Context): Boolean {
        if (!slackReady(ctx)) return false
        val store = try { DownloadStore.of(ctx) } catch (e: Exception) { return false }
        if (waitingReqs(ctx, store).isNotEmpty()) return true
        return autoNovels(ctx).isNotEmpty()
    }

    /* Keeps posting and fetching while this process is alive. The
       read-aloud notification is what holds the process once the
       screen is off — pictures do not post a second one. One auto
       post per the wait in Settings. The novel being read goes
       first when that option is on; otherwise the most recently
       read novel that still has a due chapter. The post does not
       wait for that png — Slack can take much longer than the gap,
       and sitting on it delayed every later request. */
    suspend fun runBackground(ctx: Context) {
        val app = ctx.applicationContext
        /* A wake sent while no loop was asleep is spent: this run
           starts with a pass anyway. */
        wake.tryReceive()
        while (true) {
            if (!slackReady(app)) return
            report("Saving chapter pictures that Slack already finished")
            resumeWaitingNow(app)
            val posted = runAutoPass(app)
            val gap = autoGapMs(app)
            val wait = backgroundWaitMs(
                hasBackgroundWork(app), posted, autoLastAt(app),
                gapMs = gap,
            )
            if (wait <= 0L) return
            report("Waiting ${waitLabel(wait)} before making the next picture")
            waitingForNext = true
            try {
                withTimeoutOrNull(wait) { wake.receive() }
            } finally {
                waitingForNext = false
            }
        }
    }

    /* True when a picture was asked for. */
    private fun runAutoPass(app: Context): Boolean {
        if (!autoReady(autoLastAt(app), gapMs = autoGapMs(app))) return false
        val slack = slackPoster(app) ?: return false
        val folder = app.appPrefs.libraryFolder.orEmpty()
        for (rec in autoNovels(app)) {
            val dirName = try {
                DownloadStore.of(app).dirNameOrGuess(folder, rec.slug, rec.title)
            } catch (e: Exception) { "" }
            if (dirName.isEmpty()) continue
            val novel = Novel(app, folder, dirName, rec.slug)
            val chapters = novel.chapters
            if (chapters.isEmpty()) continue
            adoptDue(slack, novel, chapters, rec)
            /* The Slack look above can take minutes, and a post costs a
               picture: not for a novel marked as read meanwhile. */
            if (novelRead(app, novel.slug)) continue
            if (autoTakeOne(novel, rec, chapters)) return true
        }
        return false
    }

    /* True when this sweep started a request. False when nothing is due —
       do not mark a skipped chapter as tried. */
    private fun autoTakeOne(novel: Novel, rec: NovelRec, chapters: List<String>): Boolean {
        val app = novel.ctx
        val slug = novel.slug
        val (every, from) = cadenceFor(app, slug)
        /* 0 for a novel never read aloud */
        val readingAt = ReadingSpot.load(app.appPrefs, slug)?.let { Scenes.chapterNumber(it.chapter) } ?: 0
        val chapter = nextDueName(chapters, from, every, lastCount(rec.complete), readingAt) { ch ->
            when (imageAction(app, novel.folder, slug, ch)) {
                ImageAction.HIDE -> true
                ImageAction.POLL -> {
                    markAutoTried(app, autoTriedKey(slug, ch))
                    true
                }
                /* never posted, or its post is overdue */
                ImageAction.GENERATE ->
                    app.appPrefs.getBoolean(autoTriedKey(slug, ch, postedAt(app, novel.folder, slug, ch)), false)
            }
        } ?: return false
        /* Listing can name a chapter whose file is not here yet.
           Leave it untried so the next pass retries when it arrives. */
        val ask = Ask(novel, chapter)
        if (ask.text.isNullOrEmpty()) {
            report("${ask.where} — chapter file is not downloaded yet")
            return false
        }
        markAutoLast(app)
        val tried = autoTriedKey(slug, chapter, postedAt(app, novel.folder, slug, chapter))
        val failure = askSlack(ask, wait = false).exceptionOrNull()
        if (!slackOutOfReach(failure)) markAutoTried(app, tried)
        return true
    }

    /* Whether Slack could not be reached or was too busy to answer, so the
       same call may well work later. An automatic attempt that ended this
       way is not spent: the tried mark is never cleared, so a pass that
       woke while the phone was offline, or lost its connection halfway as
       the phone left Wi-Fi, spent the chapter for good. Such a chapter is
       simply tried again one gap later. Any other failure is final, an
       IOException included: "this chapter is empty" and Slack's own errors
       are IOExceptions too, and leaving those untried would block the
       queue on one chapter for ever. */
    fun slackOutOfReach(failure: Throwable?): Boolean =
        generateSequence(failure) { e -> e.cause }.take(8).any { e ->
            e is java.net.UnknownHostException ||
                e is java.net.SocketException ||
                e is java.io.InterruptedIOException ||
                e is javax.net.ssl.SSLException ||
                (e as? SlackPoster.ApiException)?.code == "ratelimited"
        }

    enum class ImageAction { HIDE, GENERATE, POLL }

    /* Hide when the png is already saved. Poll when Slack already
       has this chapter's post — do not offer Generate again until that
       one is overdue. */
    fun imageAction(hasImage: Boolean, postedAt: Long?, now: Long = System.currentTimeMillis()): ImageAction = when {
        hasImage -> ImageAction.HIDE
        postedAt != null && !overdue(postedAt, now) -> ImageAction.POLL
        else -> ImageAction.GENERATE
    }

    private fun postedAt(ctx: Context, folder: String, slug: String, chapter: String): Long? {
        val store = DownloadStore.of(ctx)
        val reqs = store.imageReqs(folder, slug, chapter)
        return lastPosted(
            reqs.maxOfOrNull { it.startedAt },
            storedThreads(store.chapterSlack(folder, slug, chapter), reqs.map { it.threadTs }),
        )
    }

    fun imageAction(
        ctx: Context,
        folder: String,
        slug: String,
        chapter: String,
    ): ImageAction {
        if (folder.isEmpty() || slug.isEmpty() || chapter.isEmpty()) {
            return ImageAction.GENERATE
        }
        return imageAction(
            hasImage = linkedImage(ctx, folder, slug, chapter) != null,
            postedAt = postedAt(ctx, folder, slug, chapter),
        )
    }

    /* One chapter and what is on record about its picture. */
    private class Ask(private val novel: Novel, private val chapter: String) {
        val ctx = novel.ctx
        private val folder = novel.folder
        private val dirName = novel.dirName
        private val slug = novel.slug
        private val store = DownloadStore.of(ctx)
        val key = "$folder\u0000$slug\u0000$chapter"
        val where = describe(dirName, chapter)
        val image get() = linkedImage(ctx, folder, slug, chapter)
        val reqs get() = store.imageReqs(folder, slug, chapter)

        fun threads(reqs: List<ChapterImageReq>) =
            storedThreads(store.chapterSlack(folder, slug, chapter), reqs.map { it.threadTs })

        val text by lazy { novel.text(chapter) }

        /* The name the chapter was posted under, or would be. null when it
           never was and its file cannot be read. */
        fun hash(reqs: List<ChapterImageReq>): String? =
            reqs.firstOrNull { it.hash.isNotEmpty() }?.hash ?: text?.let { Scenes.contentHash(it) }

        private fun markAsked(hash: String, threadTs: String, at: Long) =
            store.rememberImageReq(folder, slug, chapter, hash, threadTs, at)

        /* An overdue post is forgotten for the new one: the wait looks in the
           threads on record, and Slack does not always say the new one. */
        fun posted(post: SlackPoster.Post) {
            store.clearChapterSlack(folder, slug, chapter)
            markAsked(post.hash, post.threadTs.orEmpty(), System.currentTimeMillis())
        }

        fun fail(why: String, cause: Exception = IOException(why)): Result<Boolean> {
            report("$where — $why")
            return Result.failure(cause)
        }

        /* Files what Slack answered: saves the picture, forgets a post Slack
           no longer has, or keeps waiting. Waiting keeps the time the
           picture was asked for: writing the time of each look instead
           meant no wait ever ran out. */
        fun settle(hash: String, found: SlackPoster.Existing): Look {
            val askedAt = reqs.maxOfOrNull { it.startedAt }
            val look = lookOf(found, onDisk = image != null, askedAt)
            when (look) {
                Look.SAVED -> found.png?.let { keep(it, found.alt) }
                Look.GONE -> store.clearChapterSlack(folder, slug, chapter)
                else -> {
                    for (ts in found.threads) markAsked(hash, ts, lastPosted(askedAt, listOf(ts)) ?: System.currentTimeMillis())
                    if (look != Look.WAITING) store.markImageReqLooked(folder, slug, chapter)
                }
            }
            return look
        }

        /* Write a new png, or only the caption when the file is already
           on disk. A blank incoming alt keeps a stored caption. */
        private fun keep(png: ByteArray, alt: String) = ReadPictures.withPictures(slug) { saveLocks.withLock(key) { place(png, alt) } }

        /* With the novel's pictures held still: the file chosen can be one
           another chapter has, and must not go before this record is in. */
        private fun place(png: ByteArray, alt: String) {
            /* read and written in one step, or the record could go back to a
               file that was converted in between, and is gone */
            val described = synchronized(placing) {
                image?.also { store.setChapterImage(folder, slug, chapter, it, alt) }
            }
            if (described != null) {
                if (showAlt(alt)) report("$where — saved the picture's description")
            } else {
                val dir = PictureFolder.open(ctx, folder, dirName, slug)
                    ?: throw IOException("the novel's folder could not be opened")
                /* paid for, so one that cannot be made smaller is kept as it came */
                val small = SmallPictures.encodeOrNull(png)
                val id = if (small != null) dir.write(chapter, small)
                else dir.write(chapter, png, ext = ".png", mime = "image/png")
                store.setChapterImage(folder, slug, chapter, id, alt)
                pictureSaved(ctx, folder, slug, chapter)
                report("$where — saved (${sizeLabel((small ?: png).size)})")
            }
        }

        fun answer(look: Look): Result<Boolean> = when (look) {
            Look.SAVED -> Result.success(true)
            Look.GONE -> fail("Slack no longer has this chapter posted")
            Look.OVERDUE -> fail("no picture came within a month")
            Look.NOT_POSTED, Look.WAITING -> fail("Slack has no picture yet")
        }
    }

    /* Asks Slack for this chapter's picture and stays until it is here, for
       some minutes. One that takes longer, or a connection lost meanwhile,
       is left to the background pass: with no automatic pictures on, nothing
       else looked for it until the app was opened again. */
    fun request(
        ctx: Context,
        folder: String,
        dirName: String,
        slug: String,
        chapter: String,
    ): Result<Boolean> {
        val got = askSlack(Ask(Novel(ctx, folder, dirName, slug), chapter), wait = true)
        if (got.isFailure) ImageService.startIfNeeded(ctx)
        return got
    }

    /* Posts the chapter, unless Slack has it already. */
    private fun askSlack(ask: Ask, wait: Boolean): Result<Boolean> {
        return try {
            val slack = slackPoster(ask.ctx) ?: return ask.fail("Slack is not set in Settings")
            /* From the first read of the request rows to the row a post
               writes, one caller per chapter. The Generate button and
               the automatic pass both ran this at once on the same
               chapter, both read "nothing posted", and both posted:
               one picture paid for twice. With the lock, the second
               caller reads the first one's row and takes the "already
               asked" path. The minutes-long wait for the png stays
               outside it. */
            val hash = requestLocks.withLock(ask.key) {
                val text = ask.text ?: return ask.fail("could not read this chapter")
                if (text.isEmpty()) return ask.fail("this chapter is empty")
                val reqs = ask.reqs
                val hash = ask.hash(reqs) ?: Scenes.contentHash(text)
                report("${ask.where} — checking Slack for a picture already made")
                val onRecord = ask.settle(hash, slack.findExisting(hash, ask.threads(reqs)))
                if (onRecord == Look.SAVED) return ask.answer(onRecord)
                if (onRecord == Look.WAITING) {
                    report("${ask.where} — Slack is already making this picture")
                    return@withLock hash
                }
                val chapter = slack.upload(text)
                /* Another phone may have posted it: that is not on record here,
                   and only a new reading of the channel shows it. The last
                   thing before sharing it, or both phones pay for a picture. */
                val inChannel = ask.settle(chapter.hash, slack.findNow(chapter.hash))
                if (inChannel == Look.SAVED) return ask.answer(inChannel)
                if (inChannel.mayPost) {
                    report("${ask.where} — asking Slack to make a picture")
                    ask.posted(slack.share(chapter))
                    report("${ask.where} — asked Slack to make a picture")
                } else {
                    report("${ask.where} — Slack is already making this picture")
                }
                chapter.hash
            }
            if (!wait) return Result.success(true)
            report("${ask.where} — waiting for Slack")
            ask.answer(ask.settle(hash, slack.waitForImage(hash, ask.threads(ask.reqs), SlackPoster.MAX_WAIT_MS)))
        } catch (e: Exception) {
            ask.fail("could not finish (${e.message})", e)
        }
    }

    /* One Slack lookup, no new post. Poll image uses this so a missed
       png can be fetched without uploading the chapter again. */
    fun poll(
        ctx: Context,
        folder: String,
        dirName: String,
        slug: String,
        chapter: String,
    ): Result<Boolean> {
        val ask = Ask(Novel(ctx, folder, dirName, slug), chapter)
        return try {
            val slack = slackPoster(ctx) ?: return ask.fail("Slack is not set in Settings")
            report("${ask.where} — checking Slack again")
            val reqs = ask.reqs
            val hash = ask.hash(reqs)
                ?: return ask.fail("could not read this chapter")
            ask.answer(ask.settle(hash, slack.findExisting(hash, ask.threads(reqs))))
        } catch (e: Exception) {
            ask.fail("could not read Slack (${e.message})", e)
        }
    }

    /* Pictures Slack still owes us. Those a novel marked as read no
       longer wants are left out, not forgotten: marked unread again,
       they still arrive. */
    private fun waitingReqs(ctx: Context, store: DownloadStore): List<ChapterImageReq> = try {
        store.waitingImageReqs().filter { ReadPictures.allowed(ctx, it.slug, it.chapter) }
    } catch (e: Exception) { emptyList() }

    /* Waiting downloads first, novels last-read first, then the next
       auto post. Called from the loop so a backgrounded listen still
       finishes a png that landed after we left. */
    private fun resumeWaitingNow(app: Context) {
        val slack = slackPoster(app) ?: return
        val store = DownloadStore.of(app)
        val waiting = waitingReqs(app, store).groupBy({ it.folder to it.slug }, { it.chapter })
        if (waiting.isEmpty()) return
        val count = waiting.values.sumOf { it.distinct().size }
        report(
            if (count == 1) "Finishing 1 picture Slack already started"
            else "Finishing $count pictures Slack already started",
        )
        val novels = waiting.map { (novel, chapters) ->
            val (folder, slug) = novel
            val lastRead = try { store.novel(folder, slug)?.lastRead } catch (e: Exception) { null }
            Triple(novel, chapters, lastRead ?: 0L)
        }
        for ((novel, chapters) in byLastRead(novels, { it.third }, { it.first.second })) {
            val (folder, slug) = novel
            val dir = try {
                store.dirNameOrGuess(folder, slug, store.novel(folder, slug)?.title.orEmpty())
            } catch (e: Exception) { null }
            if (dir == null) {
                report("$slug — could not find this novel's folder")
                continue
            }
            adoptFromSlack(slack, Novel(app, folder, dir, slug), chapters)
        }
    }

    /* One novel and its chapter files, listed once, when first asked for. A
       loop over a novel's chapters used to resolve the site order and the
       whole listing again for every chapter it asked about — thousands of
       reads per pass on a long book. Build one per novel per loop; a loop
       that writes chapter files the listing would then include must not
       reuse one. */
    private class Novel(val ctx: Context, val folder: String, val dirName: String, val slug: String) {
        private val treeUri = Uri.parse(folder)
        private val names by lazy {
            /* No list when reading the order fails: chapterNames keeps the
               list it makes, and one that lost the site's order would stay,
               and choose the wrong chapters to pay for. The next pass asks
               again. A novel with no order on record is listed by number. */
            try {
                val order = DownloadStore.of(ctx).getChapterOrder(folder, slug)
                ChapterListActivity.chapterNames(ctx, treeUri, dirName, order, slug)
            } catch (e: Exception) { null }
        }

        val chapters: List<String> get() = names?.ordered.orEmpty()

        private fun ref(chapter: String) = names?.let { it.translated[chapter] ?: it.source[chapter] }

        fun text(chapter: String): String? = ref(chapter)?.let { Zips.readRef(ctx.contentResolver, treeUri, it) }

        /* The title in the chapter's heading, from a short read of the
           file, not the whole chapter. */
        fun title(chapter: String): String {
            ImportedBook.givenName(chapter)?.let { return it }
            val ref = ref(chapter) ?: return ""
            return headingTitle(Zips.firstLine(ctx.contentResolver, treeUri, ref).orEmpty())
        }
    }

    data class Saved(
        val chapter: String,
        val number: Int,
        val label: String,
        val uri: Uri,
        val alt: String = "",
        val title: String = "",
        val ord: Int = 0,
    )

    /* Slack's description after trim. Padding is not a caption. */
    fun altText(alt: String): String = alt.trim()

    /* Title half of a heading line — "Chapter 21: The oath" →
       "The oath". A bare "Chapter 21" has no title. */
    fun headingTitle(text: String): String {
        val line = text.lineSequence().firstOrNull()?.trim().orEmpty()
        return Extractor.parseHeading(line).second.trim()
    }

    /* First line of the picture list: "{number}: {title}".
       An unnumbered chapter uses its stem. A missing title
       keeps the number so the row still names the chapter. A
       page of a book without chapters is just "Page {number}". */
    fun galleryChapterLine(number: Int, title: String, label: String = ""): String {
        val t = title.trim()
        val l = label.trim()
        if (number == Int.MAX_VALUE || number < 1) {
            return t.ifEmpty { l }
        }
        val name = t.ifEmpty { if (l == number.toString()) "" else l }
        return when (name) {
            "" -> number.toString()
            ImportedBook.pageName(number) -> name
            else -> "$number: $name"
        }
    }

    /* Chapter line, then the picture's own title on the next
       line. Either half can stand alone. */
    fun galleryCaption(
        number: Int,
        title: String,
        imageTitle: String,
        label: String = "",
    ): String {
        val head = galleryChapterLine(number, title, label)
        val body = if (showAlt(imageTitle)) altText(imageTitle) else ""
        return when {
            head.isEmpty() -> body
            body.isEmpty() -> head
            else -> "$head\n$body"
        }
    }

    fun galleryCaption(item: Saved): String =
        galleryCaption(item.number, item.title, item.alt, Scenes.chapterStem(item.chapter))

    /* How tall the picture is once it is fitted to the row.
       A reserved square left a hole under a wide picture
       before the title. */
    fun galleryDrawnH(boxW: Int, imgW: Int, imgH: Int, maxH: Int): Int {
        if (boxW < 1 || imgW < 1 || imgH < 1) return maxH.coerceAtLeast(1)
        val h = (boxW.toLong() * imgH / imgW).toInt().coerceAtLeast(1)
        return minOf(h, maxH.coerceAtLeast(1))
    }

    /* Empty box before the file is drawn. Wide, like the
       pictures Slack sends, so the title does not sit under
       a tall hole. */
    fun galleryPlaceholderH(boxW: Int, maxH: Int): Int {
        val wide = (boxW * 9 / 16).coerceAtLeast(1)
        return minOf(wide, maxH.coerceAtLeast(1))
    }

    /* Empty / whitespace is not a caption — hide it so an older
       row or a disk-adopted png does not draw a blank line. */
    fun showAlt(alt: String): Boolean = altText(alt).isNotEmpty()

    /* The automatic passes ask Slack for a missing caption once per
       picture: once Slack has answered for `image`, it is left alone,
       caption or not. A replaced picture usually keeps its old file
       name, so what gives it its own look is the save forgetting the
       chapter's looks (forgetCaptionLooks), not a different path. The
       user's own taps are not limited. */
    fun captionLookDue(chapter: String, image: String, storedAlt: String, looked: Set<String>): Boolean =
        image.isNotEmpty() && !showAlt(storedAlt) && captionLookEntry(chapter, image) !in looked

    /* The chapter's file name, then the picture's file name only: the
       set lives in the shared "app" preferences, rewritten whole on
       every write of any key, and a full document id per picture is
       three times the bytes for nothing. A renumbered chapter (its row
       moves, its png keeps its name) is due once more, which is right.
       The entry is the chapter's file name, '/', then the picture's
       file name. '/' cannot occur in a file name, so the first '/'
       ends the chapter's name and "$chapter/" is a prefix of that
       chapter's entries only: "Chapter 3/" does not start an entry of
       "Chapter 33.txt", as a bare "Chapter 3" would. */
    fun captionLookEntry(chapter: String, image: String): String =
        "$chapter/" + image.substringAfterLast('/', image.substringAfterLast(':'))

    /* A copy of `looked` without `chapter`'s entries. */
    fun dropCaptionLooks(looked: Set<String>, chapter: String): Set<String> =
        looked.filterNotTo(HashSet()) { it.startsWith("$chapter/") }

    /* `looked` with the picture file `oldName` called `newName`. */
    fun renameCaptionLooks(looked: Set<String>, oldName: String, newName: String): Set<String> =
        looked.mapTo(HashSet()) { if (it.endsWith("/$oldName")) it.removeSuffix(oldName) + newName else it }

    /* Whether an automatic pass spends a picture's caption look.
       Slack answered for this picture, description or not: a picture
       Slack simply has no description for stays blank for ever, and
       every automatic pass walked its threads and downloaded the png
       again to find that out. Not spent when the png it had could not be saved, or the answer is
       not complete (a files.info call failed in a way that leaves a gap,
       SlackPoster.fileInfoLeavesGap, while it was built) — the answer
       may be missing its description, and only a tap would have looked again. */
    fun captionLookSpent(answer: SlackPoster.Existing, saveFailed: Boolean): Boolean =
        answer.complete && !saveFailed

    /* Chapter filenames whose row already has a picture path.
       The list mark reads this with the listing — it does not
       wait for gallery thumbs. */
    fun picturedChapters(rows: List<ChapterImage>): Set<String> {
        val out = LinkedHashSet<String>()
        for (row in rows) {
            if (row.chapter.isNotEmpty() && row.image.isNotEmpty()) out.add(row.chapter)
        }
        return out
    }

    fun picturedChapters(ctx: Context, folder: String, slug: String): Set<String> {
        if (folder.isEmpty() || slug.isEmpty()) return emptySet()
        return try {
            picturedChapters(DownloadStore.of(ctx).chapterImages(folder, slug))
        } catch (e: Exception) {
            emptySet()
        }
    }

    /* Chapter rows with a picture path, lowest chapter number first.
       The database is the record — do not walk scenes/ or drop a row
       because a file query failed. */
    fun listSaved(
        ctx: Context,
        folder: String,
        dirName: String,
        slug: String,
    ): List<Saved> {
        if (folder.isEmpty() || dirName.isEmpty() || slug.isEmpty()) return emptyList()
        val tree = Uri.parse(folder)
        val rootId = Saf.rootId(tree)
        val rows = try { DownloadStore.of(ctx).chapterImages(folder, slug) } catch (e: Exception) {
            emptyList()
        }
        val out = mutableListOf<Saved>()
        for (row in rows) {
            if (row.image.isEmpty()) continue
            val uri = DocumentsContract.buildDocumentUriUsingTree(
                tree, resolveImageDocId(rootId, dirName, row.image),
            )
            out.add(savedOf(row.chapter, uri, row.alt, ord = row.ord))
        }
        return sortSaved(out)
    }

    /* Same as listSaved, with each row's chapter title from
       the heading inside the chapter file. The picture list
       prints that above the picture's own title. */
    fun listSavedForGallery(
        ctx: Context,
        folder: String,
        dirName: String,
        slug: String,
    ): List<Saved> {
        val novel = Novel(ctx, folder, dirName, slug)
        val titles = HashMap<String, String>()
        return listSaved(ctx, folder, dirName, slug).map { item ->
            item.copy(title = titles.getOrPut(item.chapter) { novel.title(item.chapter) })
        }
    }

    /* This chapter's picture, or the closest later chapter that has
       one — walk the book's order from here, skip every chapter
       with no picture. Past the last picture, the closest earlier
       one, so the button is never a dead end while any exists. */
    fun startImageChapter(
        ordered: List<String>,
        pictured: Collection<String>,
        from: String,
    ): String? {
        val have = pictured.toSet()
        if (have.isEmpty()) return null
        val at = ordered.indexOf(from)
        val fromIdx = if (at >= 0) {
            at
        } else {
            val n = Scenes.chapterNumber(from)
            val i = if (n == null) -1 else ordered.indexOfFirst {
                (Scenes.chapterNumber(it) ?: Int.MAX_VALUE) >= n
            }
            if (i < 0) ordered.size else i
        }
        for (i in fromIdx until ordered.size) {
            if (ordered[i] in have) return ordered[i]
        }
        for (i in (fromIdx - 1).coerceAtMost(ordered.size - 1) downTo 0) {
            if (ordered[i] in have) return ordered[i]
        }
        return pictured.last()
    }

    /* How many pictures the picture list lays out ahead of the
       screen. */
    const val GALLERY_BATCH = 5

    /* Empty box the picture later fills. Capped to the row width
       so a tall screen does not leave a hole under the picture
       before the title. Same height before and after the file
       is drawn, so the list does not jump. */
    fun galleryImageSlot(screenH: Int, minH: Int, boxW: Int = 0): Int {
        val fromH = (screenH * 55 / 100).coerceAtLeast(minH.coerceAtLeast(1))
        if (boxW <= 0) return fromH
        return minOf(fromH, boxW).coerceAtLeast(minH.coerceAtLeast(1))
    }

    fun startSavedIndex(
        items: List<Saved>,
        chapter: String,
        ordered: List<String>,
    ): Int {
        val pictured = items.map { it.chapter }
        val walk = ordered.ifEmpty { pictured }
        val name = startImageChapter(walk, pictured, chapter) ?: return -1
        return items.indexOfFirst { it.chapter == name }
    }

    fun storedThreads(slackThread: String, reqThreads: Collection<String>): List<String> {
        val out = linkedSetOf<String>()
        if (slackThread.isNotEmpty()) out.add(slackThread)
        for (ts in reqThreads) if (ts.isNotEmpty()) out.add(ts)
        return out.toList()
    }

    fun savedOf(
        chapter: String,
        uri: Uri,
        alt: String = "",
        ord: Int = 0,
    ): Saved {
        val number = Scenes.chapterNumber(chapter) ?: Int.MAX_VALUE
        val label = if (number == Int.MAX_VALUE) Scenes.chapterStem(chapter) else number.toString()
        return Saved(chapter, number, label, uri, altText(alt), ord = ord)
    }

    fun sortSaved(items: List<Saved>): List<Saved> =
        items.sortedWith(compareBy<Saved> { it.number }.thenBy { it.chapter }.thenBy { it.ord })

    fun indexOfSaved(items: List<Saved>, chapter: String): Int =
        items.indexOfFirst { it.chapter == chapter }

    /* The reader inserts one object-replacement char for the picture.
       A tap on that char (or just after it) is a tap on the picture. */
    fun objectReplacementAt(text: CharSequence, off: Int): Boolean {
        if (text.isEmpty()) return false
        val i = off.coerceIn(0, text.length)
        if (i < text.length && text[i] == '\uFFFC') return true
        if (i > 0 && text[i - 1] == '\uFFFC') return true
        return false
    }

    fun imageAt(text: CharSequence, off: Int): Boolean {
        if (!objectReplacementAt(text, off)) return false
        val s = text as? android.text.Spanned ?: return false
        val start = (off - 1).coerceAtLeast(0)
        val end = (off + 1).coerceAtMost(s.length)
        return s.getSpans(start, end, ChapterImageSpan::class.java).isNotEmpty()
    }

    /* The reader embeds one ChapterImageSpan under the heading.
       Used to show the picture button for that chapter. */
    fun hasEmbeddedPicture(text: CharSequence): Boolean {
        val s = text as? android.text.Spanned ?: return false
        return s.getSpans(0, s.length, ChapterImageSpan::class.java).isNotEmpty()
    }

    /* Every picture on this chapter, in the order they were saved. */
    fun linkedPictures(
        ctx: Context,
        folder: String,
        slug: String,
        chapter: String,
    ): List<ChapterImage> {
        if (folder.isEmpty() || slug.isEmpty() || chapter.isEmpty()) return emptyList()
        return try {
            DownloadStore.of(ctx).chapterPictures(folder, slug, chapter)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /* The chapter row is the record. Do not walk scenes/ or drop a
       path because a document query failed. */
    fun linkedImage(ctx: Context, folder: String, slug: String, chapter: String): String? {
        if (folder.isEmpty() || slug.isEmpty() || chapter.isEmpty()) return null
        return try { DownloadStore.of(ctx).chapterImage(folder, slug, chapter) } catch (e: Exception) { null }
    }

    fun linkedAlt(ctx: Context, folder: String, slug: String, chapter: String): String {
        if (folder.isEmpty() || slug.isEmpty() || chapter.isEmpty()) return ""
        return try { DownloadStore.of(ctx).chapterImageAlt(folder, slug, chapter) } catch (e: Exception) { "" }
    }

    fun imageDocId(rootId: String, dirName: String, image: String): String {
        val base = "$rootId/$dirName/${Scenes.DIR}"
        return if (image.isEmpty()) base else "$base/$image"
    }

    /* The pictures folder a stored document id lies in; null for an older
       record, which is a bare file name. */
    fun picturesFolderOf(stored: String): String? =
        stored.substringBeforeLast('/', "").takeIf { it.endsWith("/" + Scenes.DIR) }

    /* The name of the novel folder that one is in. */
    fun novelFolderNameOf(stored: String): String? =
        picturesFolderOf(stored)?.removeSuffix("/" + Scenes.DIR)?.substringAfterLast('/')

    /* A stored value with a slash is the provider's document id from
       the write. A bare filename is the older row — guess the path. */
    fun resolveImageDocId(rootId: String, dirName: String, stored: String): String {
        if (stored.contains('/')) return stored
        return imageDocId(rootId, dirName, stored)
    }

    fun chapterUri(
        ctx: Context,
        folder: String,
        dirName: String,
        chapter: String,
        slug: String = "",
    ): Uri? {
        val name = linkedImage(ctx, folder, slug, chapter) ?: return null
        val tree = Uri.parse(folder)
        return DocumentsContract.buildDocumentUriUsingTree(
            tree, resolveImageDocId(Saf.rootId(tree), dirName, name),
        )
    }

    fun fullScreen(ctx: Context, uri: Uri): android.graphics.Bitmap? {
        val screen = ctx.resources.displayMetrics
        return thumb(ctx, uri, maxOf(screen.widthPixels, screen.heightPixels))
    }

    fun thumb(ctx: Context, address: Uri, edgePx: Int): android.graphics.Bitmap? {
        return try {
            val uri = SmallPictures.current(address)
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, opts)
            }
            val w = opts.outWidth
            val h = opts.outHeight
            if (w <= 0 || h <= 0) return null
            val sample = maxOf(1, minOf(w, h) / edgePx.coerceAtLeast(1))
            val dec = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            ctx.contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, dec)
            }
        } catch (e: Exception) { null }
    }

    /* Pictures from a file the reader added. Each one is saved the same
       way a generated picture is — a small file under scenes/, drawn under the
       chapter heading — and a chapter keeps every picture it had. */
    fun saveImported(
        ctx: Context,
        folder: String,
        dirName: String,
        slug: String,
        chapter: String,
        images: List<Pair<ByteArray, String>>,
    ) {
        if (images.isEmpty()) return
        ReadPictures.withPictures(slug) { placeImported(ctx, folder, dirName, slug, chapter, images) }
    }

    private fun placeImported(
        ctx: Context,
        folder: String,
        dirName: String,
        slug: String,
        chapter: String,
        images: List<Pair<ByteArray, String>>,
    ) {
        val dir = PictureFolder.open(ctx, folder, dirName, slug)
            ?: return log("${describe(dirName, chapter)} — could not save its pictures, the novel's folder could not be opened")
        val used = HashSet<String>()
        val saved = ArrayList<Pair<String, String>>()
        /* a picture the chapter shows twice is one file */
        val written = HashMap<java.nio.ByteBuffer, String>()
        for ((bytes, alt) in images) {
            if (!isUsable(bytes)) {
                log("${describe(dirName, chapter)} — a picture in the file could not be saved")
                continue
            }
            try {
                /* the book's own, so one that cannot be made smaller is kept as it came */
                val id = written.getOrPut(java.nio.ByteBuffer.wrap(bytes)) {
                    val small = SmallPictures.encodeOrNull(bytes)
                    if (small != null) dir.write(chapter, small, used)
                    else dir.write(chapter, bytes, used, ext = ".png", mime = "image/png")
                }
                saved.add(id to alt)
            } catch (e: Exception) {
                log("${describe(dirName, chapter)} — could not save a picture (${e.message})")
            }
        }
        if (saved.isNotEmpty()) {
            DownloadStore.of(ctx).setChapterPictures(folder, slug, chapter, saved)
            pictureSaved(ctx, folder, slug, chapter)
        }
    }

    private fun pictureSaved(ctx: Context, folder: String, slug: String, chapter: String) {
        forgetCaptionLooks(ctx, slug, chapter)
        try { DownloadStore.of(ctx).forgetDiskBytes(folder, slug) } catch (e: Exception) {}
    }

    private fun isUsable(bytes: ByteArray): Boolean {
        if (bytes.size < 32) return false
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return bounds.outWidth in 1..8000 && bounds.outHeight in 1..8000
    }

    /* From one picture file being deleted or named to the record that
       points at it. Without it a save could take a converted picture,
       not on record yet, for a leftover and delete it. */
    private val placing = Any()

    /* A picture that now lives in another file, and the bytes of both. */
    class Converted(val from: Uri, val to: Uri, val before: Int, val after: Int)

    /* A novel's scenes/ folder. It is listed once: DocumentFile.findFile
       asks the provider about every file there, one by one, each time it
       looks for a name, which made adding an illustrated book slower with
       every picture it had. */
    class PictureFolder private constructor(
        private val ctx: Context,
        private val folder: String,
        private val dirName: String,
        private val slug: String,
        private val docId: String,
        private val files: MutableMap<String, String>,
    ) {
        private val cr = ctx.contentResolver
        private val tree = Uri.parse(folder)
        private val store = DownloadStore.of(ctx)

        /* Whether the gallery was told to leave this folder out. */
        val hidden = Saf.hideFromGallery(cr, tree, docId, files.keys)

        /* Saves one picture of `chapter` and returns its document id. It
           takes the place of the chapter's own file of that name, unless
           that is in `used`, the names this save has taken so far. Another
           chapter's file of that name is used as it is when it holds this
           very picture. */
        fun write(
            chapter: String,
            picture: ByteArray,
            used: MutableSet<String> = HashSet(),
            ext: String = SmallPictures.EXT,
            mime: String = SmallPictures.MIME,
        ): String = synchronized(placing) {
            var same: String? = null
            val name = Scenes.freeImageName(chapter, ext) { n ->
                val id = files[n]
                val others = id?.takeIf { store.isAnotherChapters(folder, slug, chapter, it) }
                if (others != null && same == null && holds(others, picture)) same = others
                n in used || others != null
            }
            same?.let { return it }
            files.remove(name)?.let { Saf.delete(cr, tree, it) }
            create(name, picture, mime).also { used.add(name) }
        }

        private fun holds(id: String, picture: ByteArray) = Saf.readBytes(cr, tree, id).contentEquals(picture)

        private fun create(name: String, picture: ByteArray, mime: String): String {
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            val saved = Zips.writeUnder(cr, parent, Zips.partName(name), name, mime) { it.write(picture) }
            SmallPictures.savedAt(saved)
            return DocumentsContract.getDocumentId(saved).also { files[name] = it }
        }

        /* Puts a small copy in the place of a picture on record. The old
           file goes last, once the copy has been read back from the folder
           and the record points at it: a book's own illustrations cannot be
           made again. null when the picture is left as it is, because its
           file is gone, cannot be opened as a picture or would not get
           smaller. A copy already there is used as it is: the app can be
           closed between making one and recording it. Throws when it may
           work another time. */
        fun convert(stored: String): Converted? = synchronized(placing) {
            val oldId = resolveImageDocId(Saf.rootId(tree), dirName, stored)
            val oldName = files.entries.firstOrNull { it.value == oldId }?.key ?: return null
            /* deleted, or made small, since the record was read */
            if (store.chapterWithImage(folder, slug, stored) == null) return null
            val old = Saf.readBytes(cr, tree, oldId) ?: throw IOException("could not read $oldName")
            val small = SmallPictures.encode(old)?.takeIf { it.size < old.size } ?: return null
            var made: String? = null
            var newName = Scenes.freeImageName(oldName, SmallPictures.EXT) { n ->
                val id = files[n]
                if (id != null && made == null && holds(id, small)) made = n
                id != null
            }
            made?.let { newName = it }
            val newId = if (made != null) files.getValue(newName) else create(newName, small, SmallPictures.MIME)
            if (!holds(newId, small) || !store.movePicture(folder, slug, oldId, oldName, newId)) {
                if (made == null) {
                    files.remove(newName)
                    Saf.delete(cr, tree, newId)
                }
                throw IOException("could not replace $oldName")
            }
            keepCaptionLooks(ctx, slug, oldName, newName)
            files.remove(oldName)
            if (!Saf.delete(cr, tree, oldId)) log("${describe(dirName, oldName)} — could not delete the old picture, the app now uses its smaller copy")
            Converted(uri(oldId), uri(newId), old.size, small.size)
        }

        private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

        companion object {
            /* Made if it is missing and `make`. null when the folders cannot be listed:
               taking that for "no scenes/ here" would make a second one. So
               would two saves at once, hence one caller at a time. */
            @Synchronized
            fun open(ctx: Context, folder: String, dirName: String, slug: String, make: Boolean = true): PictureFolder? {
                val cr = ctx.contentResolver
                val tree = Uri.parse(folder)
                fun list(id: String) = try {
                    Saf.childrenOrNull(cr, tree, id, includeSize = false)
                } catch (e: Exception) { null }
                fun List<Saf.Entry>.dir(name: String) = firstOrNull { it.isDir && it.name == name }?.docId
                val novel = list(Saf.rootId(tree))?.dir(dirName) ?: return null
                val scenes = (list(novel) ?: return null).dir(Scenes.DIR)
                    ?: if (!make) return null else DocumentsContract.createDocument(
                        cr, DocumentsContract.buildDocumentUriUsingTree(tree, novel),
                        DocumentsContract.Document.MIME_TYPE_DIR, Scenes.DIR,
                    )?.let { DocumentsContract.getDocumentId(it) }
                    ?: return null
                val files = (list(scenes) ?: return null).filter { !it.isDir }.associateTo(HashMap()) { it.name to it.docId }
                return PictureFolder(ctx, folder, dirName, slug, scenes, files)
            }
        }
    }
}
