package dev.vtlinh.noveldownloader

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.View
import android.widget.Button
import android.widget.Toast
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* Library (launcher): every novel in the saved download folder, resumable with
   one tap — no URLs to remember. Rows come from three sources, deduped by slug:
   the novels registry, the chapter index, and a scan of the root folder's
   subdirectories (novels downloaded before the registry existed, or copied
   in from elsewhere). "+" adds a PDF, EPUB, or Kindle file from the file
   picker; the book is split into chapters, and its pictures stay with the
   chapter they came from. "Check status" asks each site for its chapter count,
   finished flag, and author; a finished novel with everything on disk shows
   a Complete tag instead of a Download button, and an ongoing novel with
   every chapter on disk shows an Up to date tag. Two tabs split the list:
   Read holds every novel the user marked as read, Novels is the rest. Each
   sorts by stars, then most recently updated. A novel shows a dot to the
   right of its name when read-aloud stopped past halfway, new chapters
   have arrived since that read, and it did not stop on the last chapter.
   The dot does not say how many chapters are left.

   Cold start: resume a live reading session when one exists; otherwise open
   the Browser when this list is empty. Console output (formerly the Home
   screen log) lives in the swipe-away footer. */
class NovelListActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SHARE_URL = "shareUrl"

        /* which Library tab is showing — kept so returning to this screen
           (and a rotate) lands on the same side */
        private const val PREF_READ_TAB = "libraryShowRead"
        private const val STATE_READ_TAB = "libraryShowRead"
    }

    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    private val store by lazy { DownloadStore.of(this) }
    private var folderKey: String? = null
    private var showingRead = false

    /* Novel URL waiting on a download folder being picked (share path). */
    private var pendingShareUrl: String?
        get() = prefs.getString("pendingShareUrl", null)
        set(v) {
            prefs.edit().apply {
                if (v == null) remove("pendingShareUrl") else putString("pendingShareUrl", v)
            }.apply()
        }

    private var importing = false

    private val pickBook =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val uris = ArrayList<Uri>()
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
            } else {
                data.data?.let { uris.add(it) }
            }
            if (uris.isNotEmpty()) importBooks(uris)
        }

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            val pending = pendingShareUrl
            pendingShareUrl = null
            if (uri != null) {
                Saf.adoptTree(this, uri)
                folderKey = uri.toString()
                pending?.let { startShareDownload(it) }
            }
        }

    /* ---- per-novel user marks (read / garbage) ---- */
    private fun isRead(slug: String) = prefs.getBoolean("novelRead:$slug", false)
    private fun setRead(slug: String, v: Boolean) =
        prefs.edit().putBoolean("novelRead:$slug", v).apply()

    /* one row of the list */
    private data class Row(
        val rec: NovelRec,
        val display: String,   // English title if known
        val local: Int,        // chapters on this device
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_novels)
        folderKey = prefs.getString("tree", null)
        if (folderKey == null) {
            findViewById<TextView>(R.id.statusText).text = "Pick a download folder first."
        }
        findViewById<Button>(R.id.addBtn).setOnClickListener { addBook() }
        findViewById<Button>(R.id.checkBtn).setOnClickListener { checkStatuses() }
        showingRead = savedInstanceState?.getBoolean(STATE_READ_TAB)
            ?: prefs.getBoolean(PREF_READ_TAB, false)
        findViewById<android.view.View>(R.id.tabNovels).setOnClickListener {
            showLibraryTab(false)
        }
        findViewById<android.view.View>(R.id.tabRead).setOnClickListener {
            showLibraryTab(true)
        }
        paintLibraryTabs()

        /* Cold start from the launcher: resume reading if a session is live,
           otherwise open the Browser when the library has nothing to show. */
        if (savedInstanceState == null && intent?.action == Intent.ACTION_MAIN) {
            if (!resumeReadingIfNeeded()) maybeOpenBrowserIfEmpty()
        }

        /* navigation drawer */
        Nav.bindDrawer(this, Nav.Screen.LIBRARY)

        /* share target (and trampoline from the old Home activity name) */
        if (savedInstanceState == null) handleIncomingShare(intent)

        /* Only while this screen is visible. The Library stays alive behind
           the reader, and collecting from a bare launch ran the full render
           — every row query, every view rebuilt — on the main thread the
           reader shares, at each queue move of a download running while the
           user reads. onResume renders on every return, which covers anything
           that moved while we were stopped. */
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                /* Re-render when a download finishes so the chapter counts
                   refresh. Live lines go to Logs, not the status strip. */
                var seenRunning = false
                launch {
                    DownloadService.runningFlow.collectLatest { r ->
                        if (r) seenRunning = true
                        else if (seenRunning) { seenRunning = false; render() }
                    }
                }
                /* the buttons show which novel is downloading or queued, so
                   re-render when that moves. Both flows replay their current
                   value on every (re)start, which onResume's render already
                   covered — skip that first one. */
                launch {
                    DownloadService.activeSlugFlow.drop(1).collectLatest { render() }
                }
                launch {
                    DownloadService.queuedSlugsFlow.drop(1).collectLatest { render() }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShare(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_READ_TAB, showingRead)
    }

    private fun showLibraryTab(read: Boolean) {
        if (showingRead == read) return
        showingRead = read
        prefs.edit().putBoolean(PREF_READ_TAB, read).apply()
        paintLibraryTabs()
        render()
    }

    private fun paintLibraryTabs() {
        val novels = !showingRead
        findViewById<android.view.View>(R.id.tabNovels).isSelected = novels
        findViewById<android.view.View>(R.id.tabRead).isSelected = showingRead
        findViewById<android.view.View>(R.id.tabNovelsIndicator).setBackgroundColor(
            if (novels) getColor(R.color.accent) else android.graphics.Color.TRANSPARENT,
        )
        findViewById<android.view.View>(R.id.tabReadIndicator).setBackgroundColor(
            if (showingRead) getColor(R.color.accent) else android.graphics.Color.TRANSPARENT,
        )
        val novelsLabel = findViewById<TextView>(R.id.tabNovelsLabel)
        val readLabel = findViewById<TextView>(R.id.tabReadLabel)
        novelsLabel.setTextColor(getColor(if (novels) R.color.accent else R.color.muted))
        novelsLabel.setTypeface(
            null,
            if (novels) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL,
        )
        readLabel.setTextColor(getColor(if (showingRead) R.color.accent else R.color.muted))
        readLabel.setTypeface(
            null,
            if (showingRead) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL,
        )
    }

    /* app opened from the launcher while a reading session was live →
       resume straight into the reader at the saved spot (the marker is
       cleared when the user backs out of reading mode) */
    private fun resumeReadingIfNeeded(): Boolean {
        val saved = prefs.getString(ChapterImages.LAST_READING_KEY, null) ?: return false
        return try {
            val o = org.json.JSONObject(saved)
            if (o.optBoolean(Documents.EXTRA_DOCUMENT)) {
                val file = o.optString(Documents.EXTRA_FILE)
                if (file.isEmpty()) return false
                DocumentFiles.openReader(this, o.optString("title").ifEmpty { Documents.UNTITLED }, file)
                return true
            }
            val slug = o.getString("slug")
            val startCh = ReaderActivity.resumeChapter(this, slug) ?: return false
            ReaderActivity.open(
                this,
                Intent(this, ReaderActivity::class.java)
                    .putExtra("dir", o.getString("dir"))
                    .putExtra("title", o.getString("title"))
                    .putExtra("slug", slug)
                    .putExtra("start", startCh),
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    /* No novels (and no folder yet) → Browser is the useful first screen. */
    private fun maybeOpenBrowserIfEmpty() {
        if (folderKey == null) {
            startActivity(Intent(this, BrowserActivity::class.java))
            return
        }
        /* Answered by the first render, which lists the library anyway.
           Listing it here as well ran the whole row query twice at the same
           moment as onResume's render — and on a new folder, both copies
           walked the root for the one-time scan. */
        openBrowserIfEmpty = true
    }

    /* set on a cold start with nothing to resume; the first render that
       learns whether the library is empty clears it */
    private var openBrowserIfEmpty = false

    private fun handOffIfEmpty(empty: Boolean) {
        if (!openBrowserIfEmpty) return
        openBrowserIfEmpty = false
        if (empty && !isFinishing) {
            startActivity(Intent(this, BrowserActivity::class.java))
        }
    }

    private fun handleIncomingShare(intent: Intent?) {
        val fromExtra = intent?.getStringExtra(EXTRA_SHARE_URL)
        val fromSend = if (intent?.action == Intent.ACTION_SEND) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            Regex("https?://\\S+").find(text)?.value
        } else null
        val typed = fromExtra ?: fromSend ?: return
        startShareDownload(typed)
    }

    /* Share / deep-link download: same gates as the browser (folder, garbage,
       API key). Stays on Library; progress is in Logs. */
    private fun startShareDownload(typed: String) {
        val site = Sites.forUrl(typed)
        if (site == null) {
            findViewById<TextView>(R.id.statusText).text =
                "Enter a novel URL from " +
                    Sites.offered(EnglishOnly.enabled(this)).flatMap { it.hosts }.joinToString(", ")
            return
        }
        val url = try {
            val (base, slug) = site.normalize(typed)
            if (base.isEmpty() || slug.isEmpty()) {
                findViewById<TextView>(R.id.statusText).text =
                    "That link doesn't name a novel — open the novel's own page and share that."
                return
            }
            base
        } catch (e: Exception) { typed }
        prefs.edit().putString("url", url).apply()
        val slugKey = Sites.slugKey(url)
        if (Garbage.isMarked(prefs, slugKey)) {
            Garbage.confirmRedownload(this, prefs, slugKey) { startShareDownload(url) }
            return
        }
        val tree = prefs.getString("tree", null)
        if (tree == null) {
            pendingShareUrl = url
            pickFolder.launch(null)
            return
        }
        folderKey = tree
        val translate = prefs.getBoolean("translate", false) && !EnglishOnly.enabled(this)
        val apiKey = (prefs.getString("apiKey", "") ?: "").trim()
        if (translate && apiKey.isEmpty()) {
            findViewById<TextView>(R.id.statusText).text =
                "Set your Anthropic API key in Settings to translate."
            return
        }
        DownloadService.request(this, url, tree, translate, apiKey)
        findViewById<TextView>(R.id.statusText).text = "Download started…"
    }

    /* re-render on every return so the RECENTLY READ section reflects the
       chapter we just came back from (onResume also follows onCreate) */
    override fun onResume() {
        super.onResume()
        /* Settings is one tap away in this screen's own drawer and can change
           the download folder. Reading it once in onCreate meant coming back
           still listed the OLD folder's novels and, worse, handed the old tree
           to the service — so chapters downloaded into the folder the user had
           just stopped using. */
        val tree = prefs.getString("tree", null)
        if (tree != folderKey) {
            folderKey = tree
            if (tree == null) {
                findViewById<TextView>(R.id.statusText).text = "Pick a download folder first."
                return
            }
        }
        render()
    }

    /* best-effort slug from a folder name: novel folders are the sanitized
       title ("English (Vietnamese)" once translated — the Vietnamese part is
       what matches the site slug) */
    private fun slugify(folderName: String): String {
        val vn = Regex("\\(([^)]+)\\)\\s*$").find(folderName)?.groupValues?.get(1) ?: folderName
        return Extractor.sanitize(vn).lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
    }

    /* Slug equality must survive punctuation drift: "Heaven's Path" is slug
       "library-of-heavens-path" on the site but the sanitized folder name
       slugifies to "library-of-heaven-s-path". Letters+digits only.

       One definition, shared with Ownership — which needs the same test to
       decide whether a claimed folder is this novel's own, and had its own
       exact-string comparison until the two dropping out of step was the bug
       that sent a scan-adopted novel into a second folder. */
    /* set by rows(): how many entries each source contributed + any error,
       so an unexpectedly empty list can explain itself */
    @Volatile private var sourceInfo = ""

    /* The list itself is pure DB reads — the root folder is listed exactly
       ONCE per picked folder (scanFolder below), its findings folded into
       the registry, and never listed again. */
    private fun rows(): List<Row> {
        val folder = folderKey ?: return emptyList()
        var err = ""
        /* After the first successful scan this screen never touches the
           filesystem again — every row comes from SQLite. So a folder the
           user deleted, an SD card that came out, or a grant revoked in
           system settings all presented as a perfectly healthy library with
           live Download buttons, and the failure only surfaced deep in a
           download log. Confirm we still hold the grant; it's one cheap
           lookup against a list the system already keeps. */
        val granted = Saf.hasGrant(contentResolver, folder)
        if (!granted) err += " folder-access-lost"
        if (granted && !store.isScanned(folder)) err += scanFolder(folder)

        val all = LinkedHashMap<String, NovelRec>()
        try {
            for (rec in store.novels(folder)) all[rec.slug] = rec
        } catch (e: Exception) { err += " registry:${e.message}" }
        val registryN = all.size
        /* chapter index knows novels the registry may not */
        try {
            for (slug in store.chapterSlugs(folder)) {
                if (slug !in all) all[slug] = NovelRec(slug, "", slug, "", 0L, -1, false, 0, 0L, 0L)
            }
        } catch (e: Exception) { err += " index:${e.message}" }

        /* merge duplicates whose slugs differ only in punctuation (folder-scan
           slug vs site slug); the richer record wins, a scan-created loser is
           deleted from the registry so the pair never reappears */
        fun score(r: NovelRec) = (if (r.url.isNotEmpty()) 4 else 0) +
            (if (r.complete) 2 else 0) + (if (r.started > 0) 1 else 0)
        val byNorm = LinkedHashMap<String, NovelRec>()
        for (rec in all.values) {
            val k = Ownership.normKey(rec.slug)
            val prev = byNorm[k]
            if (prev == null) { byNorm[k] = rec; continue }
            val win = if (score(rec) >= score(prev)) rec else prev
            val lose = if (win === rec) prev else rec
            byNorm[k] = win
            if (lose.diskCount > win.diskCount) {
                try { store.setDiskCount(folder, win.slug, lose.diskCount) } catch (e: Exception) {}
            }
            if (lose.url.isEmpty()) {
                /* The settings travel too. They are the same novel, so the
                   loser's "never translate" or auto-download answer is the
                   winner's — set on the folder-scanned row before the site
                   row appeared, and deleting the row without carrying them
                   silently reverted the novel to the app-wide switch, which
                   for translate is a money decision. Only onto a winner that
                   has no explicit answer of its own: the newest explicit
                   choice wins. */
                try {
                    if (lose.translate != null && win.translate == null) {
                        store.setTranslate(folder, win.slug, lose.translate)
                    }
                    if (lose.autoDownload && !win.autoDownload) {
                        store.setAutoDownload(folder, win.slug, true)
                    }
                    if (lose.ttsLang != null && win.ttsLang == null) {
                        store.setTtsLang(folder, win.slug, lose.ttsLang)
                    }
                    SlugMerge.lastReadToCarry(win.lastRead, lose.lastRead)?.let {
                        store.setLastRead(folder, win.slug, it)
                    }
                } catch (e: Exception) {}
                /* ...and the reading/read-aloud positions, which live in
                   prefs under the losing SLUG. They are the same novel, and
                   deleting the row without carrying these lost the user's
                   place: resumeChapter(winSlug) found nothing, the chapter
                   list highlighted nothing, and the spot was gone with no
                   message. Only onto a winner with no spot of its own — a
                   position the user made under the winning slug is newer
                   truth than the orphan. The personal star ranking is the
                   same shape: stored under the scan slug, looked up under
                   the site slug, and the library now sorts by it. */
                try {
                    val all = prefs.all
                    val e = prefs.edit()
                    for (k in SlugMerge.PREF_PREFIXES) {
                        val v = all[k + lose.slug] ?: continue
                        if (all[k + win.slug] != null) continue
                        when (v) {
                            is String -> e.putString(k + win.slug, v)
                            is Long -> e.putLong(k + win.slug, v)
                            is Int -> e.putInt(k + win.slug, v)
                            is Float -> e.putFloat(k + win.slug, v)
                            is Boolean -> e.putBoolean(k + win.slug, v)
                        }
                    }
                    e.apply()
                } catch (e: Exception) {}
                /* Hand the folder over before the row goes. They are the same
                   novel, so the loser's directory IS the winner's — but the
                   claim lives in folder_owner keyed on the losing slug, and
                   removeNovel only deletes from `novels`. Left behind, the
                   claim named a slug with no record anywhere: the folder was
                   reserved for ever against the one novel whose chapters are
                   inside it, so every later run saw the name taken by a
                   stranger and stepped aside into "Title (slug)". */
                try {
                    val loseDir = store.dirNameFor(folder, lose.slug)
                    if (loseDir != null) {
                        /* only when the winner has no directory of its own —
                           if it downloaded into a suffixed folder, that is
                           where its chapters are and it must keep it */
                        if (store.dirNameFor(folder, win.slug) == null) {
                            store.setDirName(folder, win.slug, loseDir)
                        }
                        store.claimFolderName(folder, loseDir, win.slug)
                    }
                    store.releaseFolderName(folder, lose.slug)
                } catch (e: Exception) {}
                try { store.removeNovel(folder, lose.slug) } catch (e: Exception) {}
            }
        }
        sourceInfo = "registry $registryN · index ${all.size - registryN}" +
            (if (err.isNotEmpty()) " · errors:$err" else "")

        val garbage = Garbage.all(prefs)
        return byNorm.values.filter { Ownership.normKey(it.slug) !in garbage }.map { rec ->
            Row(
                rec,
                Extractor.stripAuthor(
                    store.getTitle(folder, rec.slug) ?: rec.title.ifEmpty { rec.slug },
                    rec.author,
                ),
                /* One definition, in NovelCheck — the per-novel settings
                   screen has to arrive at the same number, and "how many
                   chapters are here" is what decides whether a check may
                   resume rather than read the whole listing. */
                NovelCheck.localCount(store, folder, rec),
            )
        }.sortedWith(
            /* unread first, then read at the bottom; within each,
               more stars first, same stars most recently updated first.
               The three latest unread reads are pinned above this
               in render(). */
            LibrarySort.comparator(
                { NovelRating.effective(prefs, it.rec) },
                { it.rec.lastDl },
                { it.rec.lastRead },
                { it.rec.started },
                { isRead(it.rec.slug) },
            ),
        )
    }

    /* One-time root scan, single ContentResolver query per directory (all
       child names in one cursor — DocumentFile's per-file metadata queries
       took minutes on big folders). Registers every unaccounted novel folder
       and records on-disk chapter counts, then marks the folder scanned so
       this never runs again. Returns an error tag or "". */
    private fun scanFolder(folder: String): String {
        val treeUri = Uri.parse(folder)
        fun children(docId: String) = Saf.children(contentResolver, treeUri, docId, includeSize = false)

        val dirs = try {
            children(DocumentsContract.getTreeDocumentId(treeUri))
                .filter { it.isDir }.associate { it.name to it.docId }   // name -> docId
        } catch (e: Exception) {
            /* don't mark scanned — retry next open once access is back */
            return " folder-access-lost(${e.message})"
        }
        fun countIn(docId: String): Int = try {
            children(docId).count { !it.isDir && ChapterName.isStored(it.name) }
        } catch (e: Exception) { 0 }

        try {
            val recs = store.novels(folder)
            val known = recs.associateBy { store.getTitle(folder, it.slug) ?: Extractor.sanitize(it.title) }
            /* a book renamed by the reader keeps its folder, whose name then
               says nothing about the title */
            val knownByDir = recs.associateBy { store.dirNameFor(folder, it.slug) }
            /* match by punctuation-insensitive key, so "Heaven s Path" folders
               find their "heavens-path" site slug (chapter index included) */
            val knownByNorm = HashMap<String, NovelRec>()
            for (r in recs) knownByNorm[Ownership.normKey(r.slug)] = r
            for (slug in store.chapterSlugs(folder)) {
                knownByNorm.putIfAbsent(
                    Ownership.normKey(slug),
                    NovelRec(slug, "", slug, "", 0L, -1, false, 0, 0L, 0L),
                )
            }
            for ((name, docId) in dirs) {
                if (name.isEmpty() || Documents.isReservedDir(name)) continue
                val slug = slugify(name)
                if (slug.isEmpty()) continue
                val rec = known[name] ?: knownByDir[name] ?: knownByNorm[Ownership.normKey(slug)]
                if (rec != null) {
                    /* known novel: refresh its on-disk count once if unindexed */
                    if (store.chapterCount(folder, rec.slug) == 0 && rec.diskCount == 0) {
                        store.setDiskCount(folder, rec.slug, countIn(docId))
                    }
                    continue
                }
                val count = countIn(docId)
                if (count == 0) continue   // not a novel folder
                store.registerNovel(folder, slug, "", name, 0L)
                store.setDiskCount(folder, slug, count)
                /* We are LOOKING AT the directory, so record it. Storing the
                   name only as the title left every adopted novel on the
                   rebuild-from-title guess — which drops anything non-ASCII,
                   i.e. exactly the copied-in folders this scan exists to
                   adopt. Tapping the row then opened a directory that does
                   not exist, permanently, and the garbage delete fell back to
                   matching by slug, where two folders that slugify alike are
                   told apart by nothing but enumeration order. */
                try { store.setDirName(folder, slug, name) } catch (e: Exception) {}
                /* ...and mark the name spoken for, but only if it is free.
                   An INSERT OR REPLACE here would take the claim from the novel
                   that really owns the folder; recording nothing at all leaves
                   the folder unclaimed, unrecorded and (the scan writes no
                   chapter rows) invisible to every ownership test — so the next
                   novel whose title sanitises to the same name moves straight
                   in and adopts this book's chapters as its own. */
                try { store.claimFolderNameIfFree(folder, name, slug) } catch (e: Exception) {}
            }
            store.markScanned(folder, System.currentTimeMillis())
        } catch (e: Exception) {
            return " scan:${e.message}"
        }
        return ""
    }

    /* `finalStatus` is a message the caller wants LEFT on screen once the
       list is up — the status sweep's outcome line. Setting it before
       calling render() looked right and was unobservable: render overwrites
       the status twice in the same main-thread turn, so no frame ever
       carried the message, and the one it erased was the warning that the
       auto-downloads a check queued were refused.

       One render at a time. Each call used to launch its own listing with
       nothing to stop two overlapping, and one Download tap moves two flows,
       so the whole query set ran twice. A newer render replaces the one in
       flight — and takes over its `finalStatus`, or a plain render arriving
       a moment after the sweep's would erase that message all over again. */
    private var renderJob: Job? = null
    private var pendingFinalStatus: String? = null

    private fun render(finalStatus: String? = null) {
        if (importing && finalStatus == null) return
        if (finalStatus != null) pendingFinalStatus = finalStatus
        /* Cancelling cannot stop a listing halfway: rows() has no suspension
           point, so its one-time scan and duplicate merge always run to the
           end, and the cancelled render just never draws. The next one waits
           for it (join below) so two listings never run at once. */
        val previous = renderJob
        previous?.cancel()
        renderJob = null
        val list = findViewById<LinearLayout>(R.id.novelList)
        val status = findViewById<TextView>(R.id.statusText)
        /* onResume always follows onCreate, so the instruction set there was
           overwritten before it could be read — a first-time user got
           "No novels found. ()", empty parens and all, instead of being told
           a folder is needed. */
        if (folderKey == null) {
            pendingFinalStatus = null
            clearList(list)
            status.text = "Pick a download folder first."
            return
        }
        val stillGranted = Saf.hasGrant(contentResolver, folderKey ?: return)
        if (!stillGranted) {
            pendingFinalStatus = null
            clearList(list)
            status.text = "The download folder is no longer available — pick it again in Settings."
            /* nothing is listed on this path, so the cold-start question
               still needs its own answer — the registry is readable without
               the folder */
            if (openBrowserIfEmpty) renderJob = lifecycleScope.launch {
                previous?.join()
                val empty = withContext(Dispatchers.IO) {
                    try { rows().isEmpty() } catch (e: Exception) { true }
                }
                handOffIfEmpty(empty)
            }
            return
        }
        status.text = "Loading…"
        val wantRead = showingRead
        renderJob = lifecycleScope.launch {
            previous?.join()
            val listing = try {
                withContext(Dispatchers.IO) { listing(wantRead) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                pendingFinalStatus = null
                status.text = "List error: ${e.message}"
                handOffIfEmpty(true)
                return@launch
            }
            handOffIfEmpty(listing.all.isEmpty())
            /* a slower listing finishing after a tab tap would paint the
               other side's rows under this tab's header */
            if (showingRead != wantRead) return@launch
            val message = pendingFinalStatus
            pendingFinalStatus = null
            if (listing.all.isEmpty()) {
                clearList(list)
                /* explain WHICH source came up empty instead of a blank shrug.
                   A message from adding a book has to survive an empty list,
                   or the failure is replaced by "No novels found". */
                status.text = message ?: "No novels found. ($sourceInfo)"
                return@launch
            }
            fetchCovers(listing.all)
            if (listing.shownCount == 0) {
                clearList(list)
                status.text = message ?: if (showingRead) "No novels marked as read" else "No novels"
                return@launch
            }
            status.text = message ?: "${listing.shownCount} novel(s)"
            paint(list, Painted(listing.recent, listing.others))
        }
    }

    /* What the list's views show right now: the RECENTLY READ rows and the
       ALL NOVELS rows, in order. Null when the views match no listing — empty,
       or a row failed to build. Everything that changes the list's children
       goes through clearList or paint, so this never describes views that
       are gone. */
    private data class Painted(val recent: List<Entry>, val others: List<Entry>) {
        val childCount get() = others.size + if (recent.isEmpty()) 0 else recent.size + 2
        fun sameShape(o: Painted) =
            recent.map { it.row.rec.slug } == o.recent.map { it.row.rec.slug } &&
                others.map { it.row.rec.slug } == o.others.map { it.row.rec.slug }
    }
    private var painted: Painted? = null

    private fun clearList(list: LinearLayout) {
        list.removeAllViews()
        painted = null
    }

    /* Change only what changed. Every event used to throw away every row and
       build them all again — tapping Download on one novel rebuilt all of
       them to change one button. A listing equal to what is on screen
       touches no view; one with the same rows in the same sections swaps
       just the rows that differ; anything else is drawn from scratch. */
    private fun paint(list: LinearLayout, want: Painted) {
        val was = painted
        if (was != null && list.childCount == was.childCount) {
            if (was == want) return
            if (was.sameShape(want)) {
                /* the RECENTLY READ header sits above its rows, and it and the
                   ALL NOVELS header above the rest */
                val othersAt = if (want.recent.isEmpty()) 0 else want.recent.size + 2
                val changed = want.recent.indices.filter { want.recent[it] != was.recent[it] }
                    .map { 1 + it to want.recent[it] } +
                    want.others.indices.filter { want.others[it] != was.others[it] }
                        .map { othersAt + it to want.others[it] }
                /* built before any is swapped in: a row that fails to build
                   sends this to the full redraw with the list untouched */
                val views = try {
                    changed.map { (at, e) -> at to buildRow(e) }
                } catch (e: Exception) { null }
                if (views != null) {
                    for ((at, v) in views) {
                        list.removeViewAt(at)
                        list.addView(v, at)
                    }
                    painted = want
                    return
                }
            }
        }
        list.removeAllViews()
        var whole = true
        if (want.recent.isNotEmpty()) {
            list.addView(sectionHeader("RECENTLY READ"))
            for (e in want.recent) {
                try { list.addView(buildRow(e)) } catch (ex: Exception) { whole = false }
            }
            list.addView(sectionHeader("ALL NOVELS"))
        }
        for (e in want.others) {
            try { list.addView(buildRow(e)) } catch (ex: Exception) { whole = false }
        }
        painted = if (whole) want else null
    }

    /* one drawn row: the novel it acts on (taps, long-press, Download) and
       what it shows */
    private data class Entry(val row: Row, val model: LibraryRow.Model)

    private class Listing(
        val all: List<Row>,
        val shownCount: Int,
        val recent: List<Entry>,
        val others: List<Entry>,
    )

    /* Everything render needs, decided off the main thread: the rows, the
       tab's share of them, the RECENTLY READ split, and what each row shows. */
    private fun listing(wantRead: Boolean): Listing {
        val rs = rows()
        if (rs.isEmpty()) return Listing(rs, 0, emptyList(), emptyList())
        val shown = rs.filter { isRead(it.rec.slug) == wantRead }
        /* the 3 novels most recently read aloud get their own section on
           top of the Novels tab — a read mark moves the novel to the
           Read tab instead of pinning it here */
        val recent = LibrarySort.recentlyRead(
            shown,
            { it.rec.lastRead },
            { isRead(it.rec.slug) },
        )
        val recentSlugs = recent.map { it.rec.slug }.toSet()
        val others = shown.filter { it.rec.slug !in recentSlugs }
        /* a row that cannot be worked out is left out, as one whose views
           failed to build always was */
        fun entries(rows: List<Row>) = rows.mapNotNull { row ->
            try { Entry(row, modelOf(row)) } catch (e: Exception) { null }
        }
        return Listing(rs, shown.size, entries(recent), entries(others))
    }

    private fun modelOf(row: Row): LibraryRow.Model {
        val rec = row.rec
        val read = isRead(rec.slug)
        val key = Ownership.normKey(rec.slug)
        val cover = DownloadEngine.coverFile(this, rec.slug)
        val coverThere = cover.exists()
        /* Decode here, off the main thread, so the row's bind only
           reads the cache. */
        if (coverThere) Covers.thumb(this, rec.slug)
        return LibraryRow.Model(
            slug = rec.slug,
            title = row.display,
            rating = NovelRating.effective(prefs, rec),
            author = rec.author,
            countLine = LibraryRow.countLine(
                LibraryRow.done(rec.complete, rec.markedComplete, rec.total, row.local),
                rec.total, row.local, rec.url,
            ),
            tag = LibraryRow.tag(
                read, rec.complete, rec.markedComplete, rec.total, row.local, rec.url,
                DownloadService.isActive(key), DownloadService.isQueued(key),
            ),
            /* Past halfway, new chapters since that read, and not already on
               the last chapter. Marked-read novels stay plain — that tab
               already says so. */
            unread = !read && LibraryUnread.show(
                prefs.getString(ReadingSpot.TTS_POS + rec.slug, null),
                rec.total,
                row.local,
                rec.lastRead,
                prefs.getLong(ReadingSpot.TTS_POS_AT + rec.slug, 0L),
                rec.lastDl,
                prefs.getLong(LibraryUnread.ADDED_PREFIX + rec.slug, 0L),
            ),
            /* never 0 for a cover that is there: 0 means no cover */
            coverStamp = if (coverThere) cover.lastModified().coerceAtLeast(1L) else 0L,
            coverSize = if (coverThere) cover.length() else 0L,
        )
    }

    private fun sectionHeader(label: String): TextView =
        TextView(this).apply {
            text = label
            textSize = 11f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.muted))
            letterSpacing = 0.08f
            setPadding(0, dp(14), 0, dp(2))
        }

    private fun buildRow(entry: Entry): View {
        val ctx = this
        val row = entry.row
        val m = entry.model
        val line = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            /* tapping the row starts (or continues) reading this novel */
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val folder = folderKey ?: return@setOnClickListener
                val dirName = store.dirNameOrGuess(folder, row.rec.slug, row.rec.title)
                /* already listening to this novel? go straight back to where
                   TTS stopped — the reader restores that chapter's scroll
                   position too — instead of via the chapter list */
                val ttsChapter = ReadingSpot.parse(prefs.getString(ReadingSpot.TTS_POS + row.rec.slug, null))
                    ?.first?.takeIf { it.isNotEmpty() }
                if (ttsChapter != null) {
                    ReaderActivity.open(
                        ctx,
                        Intent(ctx, ReaderActivity::class.java)
                            .putExtra("dir", dirName).putExtra("title", row.display)
                            .putExtra("slug", row.rec.slug)
                            /* Whichever spot is MORE RECENT — the shortcut is
                               "a novel you are listening to opens in the
                               reader", not "the read-aloud spot always wins".
                               The other two ways into the reader ask
                               resumeChapter; this one, the main way in, took
                               the TTS chapter whatever its age, and then
                               openAt wrote it back as lastCh with a fresh
                               timestamp — so an evening of scroll-reading was
                               not just skipped past but erased, with nothing
                               else holding a copy of it. */
                            .putExtra(
                                "start",
                                ReaderActivity.resumeChapter(ctx, row.rec.slug) ?: ttsChapter,
                            ),
                    )
                    return@setOnClickListener
                }
                startActivity(chapterListIntent(row, dirName))
            }
            /* long-press: read / complete / garbage / delete */
            setOnLongClickListener { showMarkSheet(row); true }
        }
        val text = android.text.SpannableStringBuilder().apply {
            append(m.title)
            /* After the name, on that line, so the rating and author keep the full width. */
            if (m.unread) {
                val mark = length
                append('\u00A0')
                setSpan(
                    UnreadMarkSpan(dp(10), dp(6), getColor(R.color.accent)),
                    mark, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            if (m.rating > 0) {
                append("\n")
                val start = length
                append(NovelRating.bar(m.rating))
                setSpan(
                    android.text.style.ForegroundColorSpan(getColor(R.color.star)),
                    start, length, 0,
                )
            }
            if (m.author.isNotEmpty()) append("\n${m.author}")
            if (m.countLine != null) append("\n${m.countLine}")
        }
        if (m.coverStamp != 0L) {
            line.addView(
                android.widget.ImageView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(60)).apply {
                        marginEnd = dp(12)
                    }
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(Covers.thumb(ctx, m.slug))
                },
            )
        }
        line.addView(
            TextView(ctx).apply {
                this.text = text
                textSize = 14f
                setTextColor(getColor(R.color.fg))
                setLineSpacing(0f, 1.15f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                if (m.unread) {
                    accessibilityDelegate = object : android.view.View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(
                            host: View,
                            info: android.view.accessibility.AccessibilityNodeInfo,
                        ) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            val spoken = info.text
                            info.text = if (spoken.isNullOrEmpty()) "Unread" else "Unread, $spoken"
                        }
                    }
                }
            },
        )
        when (m.tag) {
            LibraryRow.Tag.READ ->
                line.addView(tagPill("READ", getColor(R.color.muted), getColor(R.color.card)))
            LibraryRow.Tag.COMPLETE ->
                line.addView(tagPill("COMPLETE", Color.parseColor("#3DDC84"), Color.parseColor("#1E3527")))
            /* Caught up on an ongoing novel — same pill as COMPLETE, accent
               blue so it reads as "current" rather than "finished". */
            LibraryRow.Tag.UP_TO_DATE ->
                line.addView(tagPill("UP TO DATE", Color.parseColor("#4F8CFF"), Color.parseColor("#1A2740")))
            LibraryRow.Tag.DOWNLOADING, LibraryRow.Tag.QUEUED, LibraryRow.Tag.DOWNLOAD -> {
                val busy = m.tag != LibraryRow.Tag.DOWNLOAD
                line.addView(
                    MaterialButton(ctx).apply {
                        this.text = when (m.tag) {
                            LibraryRow.Tag.DOWNLOADING -> "Downloading…"
                            LibraryRow.Tag.QUEUED -> "Queued"
                            else -> "Download"
                        }
                        textSize = 13f
                        setTextColor(if (busy) getColor(R.color.muted) else Color.WHITE)
                        /* an explicit tint applies to every state, so a disabled
                           button would still look live — pick the colour here */
                        backgroundTintList = android.content.res.ColorStateList.valueOf(
                            getColor(if (busy) R.color.btn_secondary else R.color.accent),
                        )
                        cornerRadius = dp(8)
                        isEnabled = !busy
                        if (!busy) setOnClickListener { startResume(row.rec.url) }
                    },
                )
            }
            LibraryRow.Tag.NONE -> {}
        }
        return line
    }

    /* the pill on the right of a row: READ, COMPLETE, UP TO DATE */
    private fun tagPill(label: String, fg: Int, bg: Int): TextView =
        TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(fg)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(bg)
            }
        }

    private fun chapterListIntent(row: Row, dirName: String): Intent =
        Intent(this, ChapterListActivity::class.java)
            .putExtra("dir", dirName).putExtra("title", row.display)
            .putExtra("slug", row.rec.slug)

    /* long-press menu: read / complete / garbage / delete */
    private fun showMarkSheet(row: Row) {
        val slug = row.rec.slug
        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
            setBackgroundColor(getColor(R.color.card))
        }
        /* the title opens the novel's description */
        root.addView(
            TextView(this).apply {
                text = row.display; textSize = 15f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(getColor(R.color.fg)); setPadding(0, dp(4), 0, dp(12))
                isClickable = true; isFocusable = true
                setOnClickListener {
                    sheet.dismiss()
                    val folder = folderKey ?: return@setOnClickListener
                    val dirName = store.dirNameOrGuess(folder, slug, row.rec.title)
                    startActivity(
                        chapterListIntent(row, dirName)
                            .putExtra(ChapterListActivity.EXTRA_SHOW_INFO, true),
                    )
                }
            },
        )
        fun item(label: String, color: Int = getColor(R.color.fg), onTap: () -> Unit) =
            root.addView(
                TextView(this).apply {
                    text = label; textSize = 15f; setTextColor(color)
                    setPadding(0, dp(12), 0, dp(12))
                    isClickable = true; isFocusable = true
                    setOnClickListener { sheet.dismiss(); onTap() }
                },
            )
        item(if (isRead(slug)) "Mark as unread" else "Mark as read") {
            setRead(slug, !isRead(slug)); render()
        }
        /* Only a hand mark can be taken back — a novel the site calls
           finished stays complete. */
        val rec = row.rec
        if (!rec.complete || (rec.markedComplete && !rec.siteComplete)) {
            val on = !rec.complete
            item(if (on) "Mark as complete" else "Mark as not complete") {
                setMarkedComplete(rec, row.display, on)
            }
        }
        item("Mark as garbage…") { confirmGarbage(row) }
        item("Delete…", getColor(R.color.err)) { confirmDelete(row) }
        sheet.setContentView(root)
        sheet.show()
    }

    private fun setMarkedComplete(rec: NovelRec, title: String, on: Boolean) {
        val folder = folderKey ?: return
        lifecycleScope.launch {
            withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                try {
                    store.setMarkedComplete(folder, rec.slug, rec.title.ifEmpty { title }, on)
                } catch (e: Exception) {}
            }
            render()
        }
    }

    /* garbage: confirm, then remember the slug, delete the novel's folder and
       every trace of it — re-downloading later warns first */
    private fun confirmGarbage(row: Row) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Mark as garbage")
            .setMessage(
                "\"${row.display}\" will be removed from this list and its downloaded " +
                    "chapters deleted from your device. Downloading it again will warn you first.",
            )
            .setPositiveButton("Mark as garbage") { _, _ -> eraseNovel(row, rememberGarbage = true) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /* delete: same wipe as garbage, but the slug is not remembered — the
       novel can be downloaded again later with no warning */
    private fun confirmDelete(row: Row) {
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete novel")
            .setMessage(
                "\"${row.display}\" will be removed from this list and its downloaded " +
                    "chapters deleted from your device.",
            )
            .setPositiveButton("Delete") { _, _ -> eraseNovel(row, rememberGarbage = false) }
            .setNegativeButton("Cancel", null)
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            .setTextColor(getColor(R.color.err))
    }

    /* Do this novel's recorded chapters still open? A sample is enough — the
       question is whether the folder is somewhere on disk under a name we
       failed to match, not how much of it survives. */
    private fun filesStillThere(treeUri: Uri, folder: String, slug: String): Boolean {
        val uris = try { store.get(folder, slug).values } catch (e: Exception) { return false }
        var checked = 0
        for (u in uris) {
            if (u.isEmpty() || Zips.isGzRef(u)) continue
            val there = try {
                DocumentFile.fromSingleUri(this, Uri.parse(u))?.exists() == true
            } catch (e: Exception) { false }
            if (there) return true
            if (++checked >= 5) break
        }
        return false
    }

    private fun eraseNovel(row: Row, rememberGarbage: Boolean) {
        val folder = folderKey ?: return
        val slug = row.rec.slug
        val status = findViewById<TextView>(R.id.statusText)
        /* Not while it is downloading. Everything else that touches a novel's
           files asks this first — the status sweep asks twice — because a
           rename racing a download is unacceptable; this RECURSIVELY DELETES
           the folder the engine is writing into. And a queued novel would be
           started minutes later by the queue, re-downloading in full the
           thing just thrown away, into a folder the Library now filters out
           for good. */
        if (DownloadService.isBusy(Ownership.normKey(slug))) {
            Toast.makeText(
                this,
                "That novel is downloading — stop it first",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        status.text = "Removing…"
        /* remember first, so a garbage-marked novel stays gone even if
           deletion hiccups. Delete skips this — the slug is not banned.
           Reading prefs stay until the folder is actually gone: clearing
           them here is what dropped lastCh / ttsPos when SAF refused,
           even though the toast said nothing was removed. */
        if (rememberGarbage) {
            Garbage.mark(prefs, Ownership.normKey(slug))
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val treeUri = Uri.parse(folder)
            /* This recursively deletes a directory, so which one it picks has
               to be answered from the record, not rebuilt from the title. The
               name a title rebuilds is the UNSUFFIXED one — for a novel pushed
               off a colliding name, that is the OTHER novel's folder, and the
               fallback arm below (match by slug) meant which of the two got
               deleted came down to the order the provider happened to
               enumerate them in. The recorded directory settles it; the slug
               arm is only for a library older than that column. */
            var deleted = true
            try {
                val dirName = try {
                    store.dirNameOrGuess(folder, slug, row.rec.title)
                } catch (e: Exception) { Extractor.folderName(row.rec.title.ifEmpty { slug }, slug) }
                val kids = Saf.children(
                    contentResolver, treeUri, DocumentsContract.getTreeDocumentId(treeUri), includeSize = false,
                )
                /* The recorded name first — it is the only one that can be
                   trusted when two novels' titles sanitise alike. The slug
                   match stays as a FALLBACK for when that name isn't on disk
                   (the user renamed the folder, a restore recreated it): its
                   danger was being tried alongside the recorded name, where
                   the provider's enumeration order decided which of two
                   colliding novels got deleted. */
                val dir = kids.firstOrNull { it.isDir && it.name == dirName }
                    ?: kids.firstOrNull { it.isDir && slugify(it.name) == slug }
                if (dir != null) {
                    /* a refusal is REPORTED, not thrown */
                    deleted = DocumentsContract.deleteDocument(
                        contentResolver,
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, dir.docId),
                    )
                } else if (row.local > 0 && filesStillThere(treeUri, folder, slug)) {
                    /* Not found by name, but its chapters still open — so the
                       folder is out there under a name we don't know (renamed
                       in a file manager, recreated by a restore). Wiping the
                       record then left a directory of chapters nothing in the
                       app could name, list or remove, with the novel hidden
                       from the Library for good.

                       Asked of the FILES, not of the count. `disk_count` is
                       never lowered when a folder disappears from underneath
                       the app, so "the count says it has chapters" was true
                       forever for a novel the user had already deleted by
                       hand — and that row could then never be removed from
                       the Library at all. */
                    deleted = false
                }
            } catch (e: Exception) { deleted = false }
            if (!deleted) {
                /* The folder is still there. Erasing the record anyway left a
                   directory of chapters nothing in the app could name, list or
                   remove — so keep the novel, say so, and let the user try
                   again. */
                if (rememberGarbage) {
                    Garbage.unmark(prefs, Ownership.normKey(slug))
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@NovelListActivity,
                        "Could not delete that novel's folder — nothing was removed",
                        Toast.LENGTH_LONG,
                    ).show()
                    render()
                }
                return@launch
            }
            prefs.edit().apply {
                for (k in NovelErase.prefKeysIfDeleted(folderDeleted = true, slug)) remove(k)
            }.apply()
            try { store.removeNovel(folder, slug) } catch (e: Exception) {}
            try { store.clear(folder, slug) } catch (e: Exception) {}
            try { store.setChapterOrder(folder, slug, emptyList()) } catch (e: Exception) {}
            /* let go of the folder name too, or it stays reserved for a novel
               that no longer exists and pushes the next one into a suffix */
            try { store.releaseFolderName(folder, slug) } catch (e: Exception) {}
            try { DownloadEngine.coverFile(this@NovelListActivity, slug).delete() } catch (e: Exception) {}
            CoverPicks.delete(this@NovelListActivity, slug)
            withContext(Dispatchers.Main) { render() }
        }
    }

    /* Download INLINE: stay on this page. The service queues requests made
       while another novel is downloading, so tapping several Download buttons
       just lines them up. */
    private fun startResume(url: String) {
        val tree = folderKey ?: return
        val wasRunning = DownloadService.runningFlow.value
        prefs.edit().putString("url", url).apply()
        DownloadService.request(
            this, url, tree,
            translate = prefs.getBoolean("translate", false),
            apiKey = prefs.getString("apiKey", "") ?: "",
        )
        val msg = if (wasRunning) "Queued for download." else "Download started…"
        findViewById<TextView>(R.id.statusText).text = msg
        DownloadService.appendLog(msg)
    }

    /* Ask each site for its chapter count, finished flag, and author. A row
       with no URL (legacy or folder-scanned) is probed at each site's
       canonical slug URL first. A novel is complete when the site says
       finished AND every chapter is on disk. */
    private fun addBook() {
        if (folderKey == null) {
            Toast.makeText(this, "Pick a download folder first — it's in Settings", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            putExtra(Intent.EXTRA_MIME_TYPES, ImportedBook.MIME_TYPES)
        }
        pickBook.launch(intent)
    }

    private fun importBooks(uris: List<Uri>) {
        if (importing) return
        val tree = folderKey ?: return
        importing = true
        val add = findViewById<Button>(R.id.addBtn)
        add.isEnabled = false
        val status = findViewById<TextView>(R.id.statusText)
        lifecycleScope.launch {
            var ok = 0
            var bad = 0
            var added: String? = null
            var failed: String? = null
            try {
                for ((i, uri) in uris.withIndex()) {
                    val name = displayNameOf(uri)
                    if (uris.size > 1 && !isDestroyed) status.text = "Saving ${i + 1} of ${uris.size}…"
                    try {
                        /* Finish the copy even if this screen goes away
                           mid-save. A half-written book would sit in the
                           library with no way to tell it was unfinished. */
                        added = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                            BookImport.import(this@NovelListActivity, Uri.parse(tree), uri, name) { line ->
                                runOnUiThread { if (!isDestroyed) status.text = line }
                            }
                        }
                        ok++
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: ImportedBook.CannotRead) {
                        bad++
                        failed = "$name — ${e.message}"
                    } catch (e: Exception) {
                        bad++
                        failed = "$name — ${ImportedBook.COULDNT}"
                    }
                }
            } finally {
                importing = false
                if (!isDestroyed) add.isEnabled = true
            }
            if (isDestroyed) return@launch
            val finalStatus = when {
                ok == 1 && bad == 0 -> added
                ok > 0 && bad == 0 -> "Added $ok books."
                ok > 0 -> {
                    val books = if (ok == 1) "1 book" else "$ok books"
                    "Added $books. $bad couldn't be read."
                }
                uris.size == 1 -> failed ?: "Couldn't add that file."
                else -> "Couldn't read those files."
            }
            if (ok > 0 && showingRead) {
                showingRead = false
                prefs.edit().putBoolean(PREF_READ_TAB, false).apply()
                paintLibraryTabs()
            }
            render(finalStatus)
        }
    }

    private fun displayNameOf(uri: Uri): String {
        return try {
            contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null,
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) {
            null
        } ?: uri.lastPathSegment ?: "book"
    }

    private fun checkStatuses() {
        val folder = folderKey ?: return
        val btn = findViewById<Button>(R.id.checkBtn)
        val status = findViewById<TextView>(R.id.statusText)
        btn.isEnabled = false
        /* Check status discarded everything the engine had to say. Its notes
           — which listed links carry no chapter number, and so can never be
           downloaded — go to Logs. */
        val engine = DownloadEngine(
            this,
            { line -> DownloadService.appendLog(line) },
            {},
            { _, _ -> },
        )
        lifecycleScope.launch {
            /* Skip only a novel that is genuinely done — the site has
               finished it AND every chapter is here. The stored flag alone
               isn't that: it can be set on a novel still missing chapters,
               which is precisely the novel a check should look at. Same test
               the rows use to decide between a Complete tag and a Download
               button, so what the list offers and what a check visits agree.
               A novel whose chapter order was never indexed is checked once
               more regardless, so the reader gets its ordering. */
            /* Guarded, and released in a finally. rows() and
               chapterOrderCount both hit the database, and this is a bare
               launch with no handler — a locked or full database took the
               whole app down before the sweep had visited a single novel. The
               writes further down were wrapped for exactly this reason; the
               reads that decide WHAT to visit were left exposed, as was the
               button, which stayed dead until the screen was recreated. */
            val targets = try { withContext(Dispatchers.IO) {
                rows().filter {
                    val done = LibraryRow.settled(it.rec.complete, it.rec.total, it.local)
                    /* A check renames and dedupes. Running that over a novel
                       the service is downloading right now means two passes
                       moving the same files: the download writes a chapter,
                       the check renames it out from under the write, and the
                       counts they each save contradict each other. Leave a
                       busy novel to its download — it renames on the way out
                       anyway. */
                    !ImportedBook.fromFile(it.rec.url) &&
                        !DownloadService.isBusy(Ownership.normKey(it.rec.slug)) &&
                        (!done || store.chapterOrderCount(folder, it.rec.slug) == 0)
                }.map { NovelCheck.Target(it.rec, it.display, it.local) }
            } } catch (e: Exception) {
                status.text = "Couldn't read the library — ${e.message}"
                btn.isEnabled = true
                return@launch
            }
            if (targets.isEmpty()) {
                status.text = "Nothing to check — all novels are complete and indexed."
                btn.isEnabled = true
                return@launch
            }
            status.text = "Checking…"
            DownloadService.appendLog("Checking ${targets.size} novel(s).")
            val result = NovelCheck.sweep(
                this@NovelListActivity, engine, store, folder, targets,
            ) { n, total ->
                DownloadService.appendLog("Checking… $n/$total")
            }
            /* A manual sweep counts as "checked recently" for the automatic
               interval — otherwise opening the app tomorrow would re-hit every
               site the user just asked. */
            StatusAutoCheck.markChecked(this@NovelListActivity)
            btn.isEnabled = true
            /* through render, not before it — render overwrites the status
               twice in the same turn, so a message set here was never seen */
            val summary =
                "Status checked (${result.asked} novel(s))." + when {
                    result.fetchUrls.isEmpty() -> ""
                    result.started == result.fetchUrls.size ->
                        " Downloading ${result.started} with missing chapters."
                    /* from the background the service start is refused — say
                       so rather than reporting downloads that never began */
                    else ->
                        " ${result.started} of ${result.fetchUrls.size} downloads started" +
                            " — the rest were refused; open the app and check again."
                }
            DownloadService.appendLog(summary)
            render(summary)
        }
    }

    /* Books added from a file have no site to take a cover from. Look them
       up once; when one arrives, draw the list again so the picture shows. */
    private fun fetchCovers(rows: List<Row>) {
        val want = rows.filter { row ->
            BookCover.needsLookup(row.rec.url, row.rec.slug, row.rec.title) &&
                !DownloadEngine.coverFile(this, row.rec.slug).let { it.exists() && it.length() > 0L }
        }
        if (want.isEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            var found = false
            for (row in want) {
                if (BookCoverFetch.forNovel(
                        this@NovelListActivity, row.rec.slug, row.rec.title, row.rec.author,
                    )
                ) found = true
            }
            if (found) withContext(Dispatchers.Main) {
                if (!isDestroyed) render()
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

/* Circle drawn in place of a no-break space after the novel's name, so the
   mark sits on that line and the lines under it stay full width. */
private class UnreadMarkSpan(
    private val diameter: Int,
    private val gap: Int,
    private val color: Int,
) : android.text.style.ReplacementSpan() {

    override fun getSize(
        paint: android.graphics.Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: android.graphics.Paint.FontMetricsInt?,
    ): Int = gap + diameter

    override fun draw(
        canvas: android.graphics.Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: android.graphics.Paint,
    ) {
        val oldColor = paint.color
        val oldStyle = paint.style
        paint.color = color
        paint.style = android.graphics.Paint.Style.FILL
        val radius = diameter / 2f
        /* Mid-glyph, not mid-line: line spacing sits below the baseline and
           would drop a line-box center down toward the rating. */
        val cy = y + (paint.ascent() + paint.descent()) / 2f
        canvas.drawCircle(x + gap + radius, cy, radius, paint)
        paint.color = oldColor
        paint.style = oldStyle
    }
}
