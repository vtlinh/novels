package dev.vtlinh.noveldownloader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* Reading mode, screen 2: one novel. The chapter list is the page;
   the circled-i opens the synopsis / ranking card. ← goes back to
   Library (or to the list, if info is showing).    Tapping a chapter
   (or Continue) opens the reader and leaves this screen so Back from
   reading lands on Library. A chapter with a picture has a button
   that opens it in a dialog with its alt text. */
class ChapterListActivity : AppCompatActivity() {

    companion object {
        /* how many places in a cached listing to spot-check before trusting it */
        private const val CACHE_PROBES = 5

        /* List window: open with this many chapters on each side of the
           current one, then grow by the same amount when the user scrolls
           within EXPAND_NEAR of either edge. A 7k-chapter novel otherwise
           builds a 7k-row adapter and jumps to a five-digit index. */
        private const val WINDOW_RADIUS = 50
        private const val EXPAND_BY = 50
        private const val EXPAND_NEAR = 10

        /* Slugs whose novel page was already asked for its details in this
           process, whatever the answer. Main thread only. */
        private val infoTried = HashSet<String>()

        private const val STATE_ON_INFO_TAB = "onInfoTab"
        private const val STATE_TAB_SLUG = "tabSlug"

        /* open on the novel's info (cover, stars, description) instead of
           its chapters — the Library long-press title asks for this */
        const val EXTRA_SHOW_INFO = "showInfo"

        class Chapters(
            val ordered: List<String>,               // chapter filenames in order
            val source: Map<String, String>,         // name -> docId or gz ref
            val translated: Map<String, String>,     // name -> docId or gz ref
            val pictured: Set<String> = emptySet(),  // filenames with a picture on the row
        )

        /* is this cached ref still backed by something on disk? */
        private fun refUsable(
            cr: android.content.ContentResolver,
            treeUri: Uri,
            ref: String,
        ): Boolean = when {
            Zips.isGzRef(ref) -> Saf.exists(cr, treeUri, Zips.gzDocId(ref))
            else -> Saf.exists(cr, treeUri, ref)
        }

        /* this screen, for the novel in the folder `dir` */
        fun intent(ctx: android.content.Context, dir: String, title: String, slug: String): Intent =
            Intent(ctx, ChapterListActivity::class.java)
                .putExtra("dir", dir).putExtra("title", title).putExtra("slug", slug)

        /* The chapters of one novel dir, with refs for both languages —
           loose .txt files and/or their compressed .gz form (loose wins,
           so chapters downloaded after compressing still show up).
           Ordered by the site's own listing sequence when known.

           When `slug` is given, the resolved listing is CACHED in the DB
           (chlist) and reused — spot-checked with two single-row queries —
           so a 7k-chapter novel opens without re-listing its folder. The
           cache is invalidated whenever chapters/order change or the
           compress pass rewrites refs. */
        fun chapterNames(
            context: android.content.Context,
            treeUri: Uri,
            dirName: String,
            siteOrder: Map<String, Int> = emptyMap(),
            slug: String? = null,
        ): Chapters {
            val cr = context.contentResolver
            val folder = treeUri.toString()
            val store = if (slug != null) DownloadStore.of(context) else null
            /* Same chapter rows the listing already keys off. The
               picture mark is the image column — do not wait for the
               synopsis-grid thumbs. */
            val pictured = ChapterImages.picturedChapters(context, folder, slug ?: "")
            if (slug != null && store != null) {
                val cached = try { store.getChapterList(folder, slug) } catch (e: Exception) { null }
                if (cached != null) {
                    /* Has anything ARRIVED? The probes below only ask after
                       what the cache already knows about, so a translation
                       written into translated/ after the listing was cached
                       was invisible for ever — see Folder.Stamp. Two
                       single-row queries, not a second walk. */
                    val here = cached.stamp?.let { s ->
                        Folder.Stamp(
                            s.dirId,
                            Saf.modified(cr, treeUri, s.dirId),
                            s.trId,
                            /* no translated/ when this was cached: its
                               creation moves the novel folder's own mtime,
                               which the other half of the stamp catches */
                            if (s.trId.isEmpty()) 0L else Saf.modified(cr, treeUri, s.trId),
                        )
                    }
                    /* Probing only the ends missed anything removed between
                       them — a chapter deleted outside the app stayed in the
                       listing, and the reader silently skipped over it with no
                       gap shown. Spread the sample across the novel; still a
                       handful of lookups, not a walk. */
                    val ok = here != null &&
                        Folder.folderUnchanged(cached.stamp, here) &&
                        Folder.cacheValid(
                            cached.ordered, cached.source, CACHE_PROBES,
                        ) { ref -> refUsable(cr, treeUri, ref) }
                    if (ok) return Chapters(cached.ordered, cached.source, cached.translated, pictured)
                    try { store.clearChapterList(folder, slug) } catch (e: Exception) {}
                }
            }
            /* Taken before the walk. Listing a 7k-file folder over SAF takes
               seconds, and a chapter saved during it clears the cache before
               we finish — so writing our result afterwards would put back a
               listing that never had that chapter, and nothing clears it
               again once the download ends. */
            val epoch = if (store != null && slug != null) store.chapterListEpoch(folder, slug) else -1L
            val dirs = Saf.children(cr, treeUri, Saf.rootId(treeUri), includeSize = false)
            val dir = dirs.firstOrNull { it.isDir && it.name == dirName }
                ?: return Chapters(emptyList(), emptyMap(), emptyMap(), pictured)
            /* The rules for what a folder holds live in Folder, which has no
               Android in it — see FolderTest. Three defects in as many
               releases came out of reasoning about them in place, and SAF
               cannot be faked off-device, so the folder is handed over as a
               list. This end does the walking; that end does the deciding. */
            /* Each mtime is read BEFORE the listing it stamps. The other way
               round, a file written between the listing and the read would be
               missing from the listing and yet stamped as already seen, and
               the cache would answer for it for good. Read first and the same
               race costs one extra walk instead. */
            val dirMod = Saf.modified(cr, treeUri, dir.docId)
            val kids = Saf.children(cr, treeUri, dir.docId)
            fun items(list: List<Saf.Entry>) =
                list.map { Folder.Item(it.name, it.docId, it.isDir, it.size) }
            val translatedId = kids.firstOrNull { it.isDir && it.name == "translated" }?.docId
            val trMod = translatedId?.let { Saf.modified(cr, treeUri, it) } ?: 0L
            val got = Folder.resolve(
                items(kids),
                translatedId?.let { items(Saf.children(cr, treeUri, it)) } ?: emptyList(),
                siteOrder,
            )
            val ordered = got.ordered
            val source = got.source
            val translated = got.translated

            /* remember the resolved listing so the next open skips the walk */
            if (slug != null && store != null && ordered.isNotEmpty()) {
                try {
                    store.saveChapterList(
                        folder, slug,
                        CachedChapterList(
                            ordered, source, translated,
                            Folder.Stamp(dir.docId, dirMod, translatedId ?: "", trMod),
                        ),
                        epoch,
                    )
                } catch (e: Exception) {}
            }
            return Chapters(ordered, source, translated, pictured)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chapters)
        val dirName = intent.getStringExtra("dir") ?: return finish()
        val title = intent.getStringExtra("title") ?: dirName
        findViewById<TextView>(R.id.chapterTitle).text = title

        /* Settings and info both key off the slug — a folder-scanned row
           opened by directory name alone has nothing to look up. */
        val settingsBtn = findViewById<ImageView>(R.id.novelSettingsBtn)
        val infoBtn = findViewById<ImageView>(R.id.novelInfoBtn)
        val slugForSettings = intent.getStringExtra("slug")
        if (slugForSettings.isNullOrEmpty()) {
            settingsBtn.visibility = android.view.View.GONE
            infoBtn.visibility = android.view.View.GONE
        } else {
            settingsBtn.setOnClickListener {
                SettingsPage.open(
                    this,
                    slug = slugForSettings,
                    dirName = dirName,
                    title = intent.getStringExtra("title") ?: title,
                    reader = null,
                    startTab = SettingsPage.TAB_NOVEL,
                    onClose = { load() },
                )
            }
        }

        /* This is a drill-in from Library, not a top-level screen — ←
           leaves, and the hamburger drawer stays locked. */
        findViewById<androidx.drawerlayout.widget.DrawerLayout>(R.id.drawerLayout)
            .setDrawerLockMode(androidx.drawerlayout.widget.DrawerLayout.LOCK_MODE_LOCKED_CLOSED)
        findViewById<ImageView>(R.id.backBtn).setOnClickListener { goBack() }

        onInfoTab = savedInstanceState?.let { state ->
            if (state.getString(STATE_TAB_SLUG) == intent.getStringExtra("slug")) {
                state.getBoolean(STATE_ON_INFO_TAB, false)
            } else false
        } ?: false
        /* ≡ from the reader is a request for the list, at the spoken
           chapter — not a restore of the last info/chapters view. */
        if (savedInstanceState == null && !intent.getStringExtra("current").isNullOrEmpty()) {
            onInfoTab = false
        }
        if (savedInstanceState == null && !slugForSettings.isNullOrEmpty() && (
                intent.getBooleanExtra(EXTRA_SHOW_INFO, false) ||
                    ChapterListFocus.opensOnInfo(
                        intent.getStringExtra("current"),
                        ReaderActivity.resumeChapter(this, slugForSettings),
                    )
                )
        ) {
            onInfoTab = true
        }
        infoBtn.setOnClickListener { showInfo(!onInfoTab) }
        showInfo(onInfoTab)
        bindNovelInfo()
    }

    private val editBook =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) bindNovelInfo()
        }

    /* A book added from the phone can be renamed, and the title this screen
       was opened with may be from before that — the reader hands over the
       one it started with. */
    private fun useStoredTitle(rec: NovelRec) {
        val title = ImportedBook.shownTitle(rec.title, rec.author)
        intent.putExtra("title", title)
        findViewById<TextView>(R.id.chapterTitle).text = title
    }

    /* Info is a view switch, not a new screen — Back from info returns
       to the chapter list rather than leaving the novel. */
    private fun goBack() {
        /* onBackPressed is overridden without super, so the gallery's own
           back callback on the dispatcher never runs here */
        if (PictureGallery.closeIfOpen()) return
        if (onInfoTab) {
            showInfo(false)
            return
        }
        finish()
    }

    override fun onBackPressed() {
        goBack()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ON_INFO_TAB, onInfoTab)
        outState.putString(STATE_TAB_SLUG, intent.getStringExtra("slug"))
    }

    /* Chapters is the page. Info is a view switch from the circled-i. Sort only
       applies to the list, so it hides with that view. The hidden side
       is INVISIBLE so the ListView still lays out and scroll-to-current
       has a real height. */
    private fun showInfo(info: Boolean) {
        onInfoTab = info
        findViewById<android.view.View>(R.id.infoTab).visibility =
            if (info) android.view.View.VISIBLE else android.view.View.INVISIBLE
        findViewById<android.view.View>(R.id.chaptersTab).visibility =
            if (info) android.view.View.INVISIBLE else android.view.View.VISIBLE
        findViewById<android.view.View>(R.id.sortBtn).visibility =
            if (info) android.view.View.GONE else android.view.View.VISIBLE
        findViewById<ImageView>(R.id.novelInfoBtn).setColorFilter(
            getColor(if (info) R.color.accent else R.color.fg),
        )
    }

    /* which view is showing; chapters is the default */
    private var onInfoTab = false

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun showContinue(show: Boolean) {
        findViewById<android.view.View>(R.id.continueBar).visibility =
            if (show) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun openChapterPicture(chapter: String) {
        val folder = getSharedPreferences("app", MODE_PRIVATE).getString("tree", null) ?: return
        val dirName = intent.getStringExtra("dir") ?: return
        val slug = intent.getStringExtra("slug") ?: return
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                ChapterImages.listSaved(this@ChapterListActivity, folder, dirName, slug)
            }
            val start = ChapterImages.indexOfSaved(items, chapter)
            if (start < 0 || isFinishing || isDestroyed) return@launch
            ChapterImagePreview.show(this@ChapterListActivity, items[start], null, auto = false)
        }
    }

    private fun openChapter(name: String, play: Boolean = false) {
        val dirName = intent.getStringExtra("dir") ?: return
        val title = intent.getStringExtra("title") ?: dirName
        /* If the reader for this novel is still alive behind us (e.g.
           reading aloud), THAT instance comes forward and jumps to the
           chapter; another novel being read aloud keeps reading. */
        ReaderActivity.open(
            this,
            Intent(this, ReaderActivity::class.java)
                .putExtra("dir", dirName)
                .putExtra("title", title)
                .putExtra("slug", intent.getStringExtra("slug"))
                .putExtra("start", name)
                .putExtra(ReaderActivity.EXTRA_PLAY, play),
        )
        /* Leave so Back from the reader hits Library, not this screen. */
        finish()
    }

    /* Novel-page info behind ℹ: cover, ranking, full synopsis.
       Fills from the store first; if description (or everything) is still
       blank, fetches the novel page once per process to fill in. */
    private fun bindNovelInfo() {
        val card = findViewById<android.widget.LinearLayout>(R.id.novelCard)
        val panel = findViewById<android.widget.LinearLayout>(R.id.novelInfo)
        val slug = intent.getStringExtra("slug")
        val folder = getSharedPreferences("app", MODE_PRIVATE).getString("tree", null)
        if (slug.isNullOrEmpty() || folder.isNullOrEmpty()) {
            card.visibility = android.view.View.GONE
            return
        }
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        /* Cover first so the card isn't a blank hole while the store answers. */
        card.visibility = android.view.View.VISIBLE
        bindCover(slug, intent.getStringExtra("title").orEmpty())
        lifecycleScope.launch {
            var rec = withContext(Dispatchers.IO) {
                try { DownloadStore.of(this@ChapterListActivity).novel(folder, slug) } catch (e: Exception) { null }
            }
            /* What is stored shows at once. Rendering only after the fetch
               left the card holding just the cover for up to the connect
               timeout on every open of a novel whose site was slow. */
            if (rec != null && ImportedBook.addedFromPhone(rec.url)) useStoredTitle(rec)
            renderNovelInfo(card, panel, rec, slug, prefs)
            /* Old downloads only have author (if that). Pull the rest when the
               synopsis, the site's rating or the cover is still missing and we know
               where the novel lives — once per process. A rating stored as none is
               asked for again too: readers may have voted since, and a page whose
               layout changed was stored as having none. A failed fetch (offline,
               a challenge-protected novel) or a page with no synopsis leaves
               the condition true for good, since setNovelInfo skips blank
               fields, and the site was asked again on every open. */
            val coverMissing = withContext(Dispatchers.IO) { SiteCover.missing(this@ChapterListActivity, slug) }
            if (rec != null && (rec.description.isEmpty() || rec.siteRating <= 0 || coverMissing) &&
                rec.url.isNotEmpty() && infoTried.add(slug)
            ) {
                val url = rec.url
                val fetched = withContext(Dispatchers.IO) {
                    try {
                        val info = NovelPageInfo.fetch(url) ?: return@withContext null
                        DownloadStore.of(this@ChapterListActivity).setNovelInfo(
                            folder, slug,
                            author = info.author,
                            altNames = info.altNames,
                            genres = info.genres,
                            source = info.source,
                            description = info.description,
                            statusLabel = info.statusLabel,
                            siteRating = info.rating,
                        )
                        info
                    } catch (e: Exception) { null }
                }
                if (fetched != null) {
                    rec = withContext(Dispatchers.IO) {
                        try { DownloadStore.of(this@ChapterListActivity).novel(folder, slug) } catch (e: Exception) { rec }
                    }
                    renderNovelInfo(card, panel, rec, slug, prefs)
                    /* after the text is up: a slow picture must not hold it back */
                    val saved = withContext(Dispatchers.IO) {
                        SiteCover.save(this@ChapterListActivity, slug, fetched.cover, DownloadService::appendLog)
                    }
                    if (saved) bindCover(slug, intent.getStringExtra("title").orEmpty())
                }
            }
            /* A file added to the library has no site cover. Look one up
               from its title and author, then show it. */
            val info = rec
            if (info != null && BookCover.needsLookup(info.url, slug, info.title)) {
                val found = withContext(Dispatchers.IO) {
                    BookCoverFetch.forNovel(this@ChapterListActivity, slug, info.title, info.author)
                }
                if (found) bindCover(slug, intent.getStringExtra("title").orEmpty())
            }
        }
    }

    private fun chip(label: String, textColor: Int, background: Int): TextView =
        TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(getColor(textColor))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setBackgroundResource(background)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }

    private fun bindCover(slug: String, title: String) {
        findViewById<android.widget.FrameLayout>(R.id.coverWrap).clipToOutline = true
        val img = findViewById<android.widget.ImageView>(R.id.coverImage)
        val letter = findViewById<TextView>(R.id.coverLetter)
        val bmp = Covers.thumb(this, slug)
        if (bmp != null) {
            img.setImageBitmap(bmp)
            img.visibility = android.view.View.VISIBLE
            letter.visibility = android.view.View.GONE
        } else {
            img.setImageDrawable(null)
            img.visibility = android.view.View.GONE
            letter.visibility = android.view.View.VISIBLE
            letter.text = title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "·"
        }
    }

    private fun renderNovelInfo(
        card: android.widget.LinearLayout,
        panel: android.widget.LinearLayout,
        rec: NovelRec?,
        slug: String,
        prefs: android.content.SharedPreferences,
    ) {
        panel.removeAllViews()
        val author = rec?.author.orEmpty()
        val alt = rec?.altNames.orEmpty()
        val genres = rec?.genres.orEmpty()
        val source = rec?.source.orEmpty()
        /* Host we fetched from, not the publisher `source` chip. A folder
           scan has no URL, so nothing to show until Check status finds it. */
        val website = rec?.url?.let { Sites.website(it) }.orEmpty()
        /* the user's mark outranks the site's own wording, which would
           otherwise still say ongoing */
        val status = if (rec?.markedComplete == true) "Completed" else rec?.statusLabel.orEmpty().ifEmpty {
            when {
                rec == null -> ""
                rec.complete -> "Completed"
                rec.total > 0 -> "Ongoing"
                else -> ""
            }
        }
        val desc = rec?.description.orEmpty()
        /* Always show the card when we have a slug — the user can rate
           even before any site info has been scraped. */
        card.visibility = android.view.View.VISIBLE
        bindCover(slug, intent.getStringExtra("title").orEmpty())

        val editBtn = findViewById<ImageView>(R.id.editBookBtn)
        if (rec != null && ImportedBook.addedFromPhone(rec.url)) {
            editBtn.visibility = android.view.View.VISIBLE
            editBtn.setOnClickListener {
                editBook.launch(
                    Intent(this, BookEditActivity::class.java)
                        .putExtra(BookEditActivity.EXTRA_SLUG, slug),
                )
            }
        } else {
            editBtn.visibility = android.view.View.GONE
        }

        val authorView = findViewById<TextView>(R.id.heroAuthor)
        if (author.isNotEmpty()) {
            authorView.text = author
            authorView.visibility = android.view.View.VISIBLE
        } else {
            authorView.visibility = android.view.View.GONE
        }

        val genresView = findViewById<TextView>(R.id.heroGenres)
        val genreLine = genres.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString(" · ")
        if (genreLine.isNotEmpty()) {
            genresView.text = genreLine
            genresView.visibility = android.view.View.VISIBLE
        } else {
            genresView.visibility = android.view.View.GONE
        }

        val chips = findViewById<android.widget.LinearLayout>(R.id.chipsRow)
        chips.removeAllViews()
        if (status.isNotEmpty()) {
            val completed = status.equals("Completed", ignoreCase = true)
            chips.addView(
                chip(
                    status,
                    if (completed) R.color.ok_fg else R.color.accent,
                    if (completed) R.drawable.bg_chip_ok else R.drawable.bg_chip_accent,
                ),
            )
        }
        if (website.isNotEmpty()) {
            val url = rec?.url.orEmpty()
            chips.addView(
                chip(website, R.color.fg, R.drawable.bg_chip).apply {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        startActivity(
                            Intent(this@ChapterListActivity, BrowserActivity::class.java)
                                .putExtra(BrowserActivity.EXTRA_URL, url),
                        )
                    }
                },
            )
        }
        if (source.isNotEmpty()) {
            chips.addView(chip(source, R.color.fg, R.drawable.bg_chip))
        }
        chips.visibility = android.view.View.VISIBLE
        findViewById<android.view.View>(R.id.chipsScroll).visibility =
            if (chips.childCount > 0) android.view.View.VISIBLE else android.view.View.GONE

        if (alt.isNotEmpty()) {
            panel.addView(
                TextView(this).apply {
                    text = alt
                    textSize = 12f
                    setTextColor(getColor(R.color.muted))
                    setPadding(0, dp(8), 0, 0)
                    setLineSpacing(0f, 1.25f)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
            )
        }

        /* Ten full stars: the user's own rating, or the website's until
           they set one. Tap the current value of your own to clear it. */
        val siteRating = rec?.siteRating ?: -1.0
        val starsRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(10), 0, dp(2))
        }
        val ratingNote = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.muted))
            gravity = android.view.Gravity.CENTER
        }
        fun paintStars(own: Int) {
            val shown = NovelRating.effective(own, siteRating)
            starsRow.removeAllViews()
            for (i in 1..NovelRating.MAX) {
                starsRow.addView(
                    TextView(this).apply {
                        text = "★"
                        textSize = 20f
                        setTextColor(
                            getColor(if (i <= shown) R.color.star else R.color.muted),
                        )
                        setPadding(dp(3), dp(4), dp(3), dp(4))
                        setOnClickListener {
                            paintStars(NovelRating.toggle(prefs, slug, i))
                        }
                    },
                )
            }
            val where = website.ifEmpty { "the website" }
            val score = "%.1f".format(siteRating)
            ratingNote.text = when {
                siteRating <= 0 -> ""
                own > 0 -> "Your rating. Readers on $where give it $score."
                else -> "Readers on $where give it $score. Tap a star to rate it yourself."
            }
            ratingNote.visibility =
                if (siteRating > 0) android.view.View.VISIBLE else android.view.View.GONE
        }
        paintStars(NovelRating.get(prefs, slug))
        panel.addView(starsRow)
        panel.addView(ratingNote)

        if (desc.isNotEmpty()) {
            panel.addView(
                TextView(this).apply {
                    text = desc
                    textSize = 14f
                    setTextColor(getColor(R.color.fg))
                    setLineSpacing(0f, 1.4f)
                    setPadding(0, dp(8), 0, 0)
                },
            )
        }
        /* The picture grid is not drawn here: onResume, which follows every
           onCreate, already does it. Drawing it here too ran two full passes
           on every open, each decoding every thumbnail. */
    }

    private var sceneJob: kotlinx.coroutines.Job? = null

    /* Pictures under the synopsis, chapter number ascending. Rows come
       from the chapter image column — not a listing of scenes/. A tap
       expands the picture; it does not open the chapter. The list
       marks are already filled from that same column in load(). */
    private fun bindSceneGrid() {
        val grid = findViewById<android.widget.LinearLayout>(R.id.sceneGrid)
        val folder = getSharedPreferences("app", MODE_PRIVATE).getString("tree", null)
        val dirName = intent.getStringExtra("dir")
        val slug = intent.getStringExtra("slug")
        if (folder.isNullOrEmpty() || dirName.isNullOrEmpty() || slug.isNullOrEmpty()) {
            pictured = emptySet()
            listAdapter?.notifyDataSetChanged()
            grid.removeAllViews()
            grid.visibility = android.view.View.GONE
            return
        }
        /* one pass at a time: an older one finishing last would put back
           the grid it read */
        sceneJob?.cancel()
        sceneJob = lifecycleScope.launch {
            val cols = 3
            val edge = ((resources.displayMetrics.widthPixels - dp(12 + 12 + 14 + 14)) / cols)
                .coerceAtLeast(dp(80))
            val thumbs = withContext(Dispatchers.IO) {
                val items = ChapterImages.listSavedForGallery(
                    this@ChapterListActivity, folder, dirName, slug,
                )
                items.map { it to ChapterImages.thumb(this@ChapterListActivity, it.uri, edge) }
            }
            if (isFinishing || isDestroyed) return@launch
            grid.removeAllViews()
            if (thumbs.isEmpty()) {
                grid.visibility = android.view.View.GONE
                return@launch
            }
            grid.visibility = android.view.View.VISIBLE
            var row: android.widget.LinearLayout? = null
            thumbs.forEachIndexed { i, (item, bmp) ->
                if (i % cols == 0) {
                    row = android.widget.LinearLayout(this@ChapterListActivity).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        layoutParams = android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                    }
                    grid.addView(row)
                }
                val cell = android.widget.LinearLayout(this@ChapterListActivity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER_HORIZONTAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        0,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f,
                    ).apply {
                        marginStart = dp(4)
                        marginEnd = dp(4)
                        bottomMargin = dp(10)
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { PictureGallery.show(this@ChapterListActivity, thumbs, i) }
                }
                cell.addView(
                    ImageView(this@ChapterListActivity).apply {
                        layoutParams = android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            edge,
                        )
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                        setBackgroundResource(R.drawable.bg_scene_thumb)
                        setPadding(dp(3), dp(3), dp(3), dp(3))
                        clipToOutline = true
                        if (bmp != null) setImageBitmap(bmp)
                        contentDescription = item.label
                    },
                )
                cell.addView(
                    TextView(this@ChapterListActivity).apply {
                        text = item.label
                        textSize = 12f
                        setTextColor(getColor(R.color.muted))
                        gravity = android.view.Gravity.CENTER
                        setPadding(0, dp(4), 0, 0)
                    },
                )
                row?.addView(cell)
            }
            val leftover = thumbs.size % cols
            if (leftover != 0) {
                repeat(cols - leftover) {
                    row?.addView(
                        android.view.View(this@ChapterListActivity).apply {
                            layoutParams = android.widget.LinearLayout.LayoutParams(0, 0, 1f)
                        },
                    )
                }
            }
        }
    }

    /* A new intent can retarget this instance (single-top or
       REORDER_TO_FRONT). Without adopting it the screen showed the old
       novel's chapters under the old title, with the ⚙ opening the old
       novel's settings. onResume follows this and reloads. */
    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)
        val changed = newIntent.getStringExtra("dir") != intent.getStringExtra("dir") ||
            newIntent.getStringExtra("slug") != intent.getStringExtra("slug")
        setIntent(newIntent)
        if (!newIntent.getStringExtra("current").isNullOrEmpty()) {
            showInfo(false)
        }
        if (newIntent.getBooleanExtra(EXTRA_SHOW_INFO, false) &&
            !newIntent.getStringExtra("slug").isNullOrEmpty()
        ) {
            showInfo(true)
        }
        if (changed) {
            /* a different novel: forget the old list rather than briefly
               showing it — and recreate so onCreate rewires the ⚙ button,
               whose click listener captured the OLD novel's slug */
            recreate()
        }
    }

    /* (re)load on every return to this screen — onResume also follows
       onCreate, so the first load happens here too — keeping the
       current-chapter highlight in sync with what was just read */
    override fun onResume() {
        super.onResume()
        load()
        bindSceneGrid()
        startLiveRefresh()
    }

    override fun onPause() {
        super.onPause()
        liveJob?.cancel()
        liveJob = null
    }

    private var loadedOnce = false
    private var loading = false
    /* a load asked for while one was running, and whether every such
       request was a live refresh that keeps the scroll */
    private var reloadWanted = false
    private var reloadKeepsScroll = false
    /* the picture sweep runs once per open of this screen, not on every
       reload — see load() */
    private var swept = false
    /* the sort direction the bound adapter was built in */
    private var shownNewestFirst = false

    /* how many rows the last FULL listing had, so a live refresh can tell how
       many chapters arrived and which way they shifted the indices */
    private var renderedCount = 0
    /* The listing the last load got, in reading order (before newest-first
       turns it round), with the LiveSaves generation read before it was
       taken and how many saved names it already accounts for. A live tick
       builds on it instead of walking — see startLiveRefresh. The count is
       read before the walk too: a name saved during it may or may not be in
       the result, so the next tick offers it again, and withSaved ignores a
       name already listed. Its source/translated refs are the walk's and do
       not cover names added since; this screen reads neither. */
    private var keptListing: Chapters? = null
    private var keptGeneration = 0L
    private var liveApplied = 0
    private var liveJob: kotlinx.coroutines.Job? = null

    /* Full chapter order for this novel (display order already applied). The
       ListView only holds [winStart, winEnd); scroll near an edge widens it. */
    private var allOrdered: List<String> = emptyList()
    private var winStart = 0
    private var winEnd = 0
    private var currentPos = -1
    /* positions in allOrdered the sleep timer read through — see SleepCrumbs */
    private var sleepRows: IntRange? = null
    private var expanding = false
    /* True from bind until the posted jump onto the current row has
       landed. onScroll at the top of a fresh window would otherwise
       grow toward chapter 1 and steal the jump — see ChapterListFocus. */
    private var settling = false
    private var listAdapter: ArrayAdapter<String>? = null
    /* Chapter filenames that have a picture on the chapter row.
       Filled with the listing, not after the synopsis-grid thumbs. */
    private var pictured = emptySet<String>()

    /* While this novel is downloading, fold newly saved chapters in as they
       land. Every saved chapter invalidates the listing cache, so a tick
       that walked the folder re-listed all of it every 5 s for the length of
       the download. A tick now takes the names saved since the listing this
       screen holds (LiveSaves) and slots them into it: one picture query,
       plus an order read and a sort only when something arrived. It still
       walks when it holds no listing yet, when the listing changed in any
       other way (a new order, a rename, a compress pass), and once more when
       the download stops — that last pass is an ordinary load, so the screen
       ends on what is really in the folder. */
    private fun startLiveRefresh() {
        val slug = intent.getStringExtra("slug") ?: return
        val key = Ownership.normKey(slug)
        liveJob?.cancel()
        liveJob = lifecycleScope.launch {
            var wasBusy = DownloadService.isBusy(key)
            while (true) {
                kotlinx.coroutines.delay(5_000)
                val busy = DownloadService.isBusy(key)
                if (busy || wasBusy) load(preserveScroll = true, liveTick = busy)
                wasBusy = busy
            }
        }
    }

    private fun labelOf(name: String) = name.removeSuffix(".txt")

    private fun windowLabels(): ArrayList<String> {
        val out = ArrayList<String>(winEnd - winStart)
        for (i in winStart until winEnd) out.add(labelOf(allOrdered[i]))
        return out
    }

    /* Center the first window on the current chapter (± WINDOW_RADIUS).
       No current chapter → start of the list. */
    private fun resetWindow(center: Int) {
        val n = allOrdered.size
        if (n == 0) {
            winStart = 0
            winEnd = 0
            return
        }
        if (center < 0) {
            winStart = 0
            winEnd = minOf(n, WINDOW_RADIUS * 2)
        } else {
            winStart = maxOf(0, center - WINDOW_RADIUS)
            winEnd = minOf(n, center + WINDOW_RADIUS + 1)
        }
    }

    private fun bindWindow(
        listView: ListView,
        preserveScroll: Boolean,
        scrollToCurrent: Boolean,
        keepPos: Int = 0,
        keepTop: Int = 0,
    ) {
        val labels = windowLabels()
        val relativeCurrent =
            if (currentPos in winStart until winEnd) currentPos - winStart else -1
        val adapter = object : ArrayAdapter<String>(
            this, R.layout.item_chapter, R.id.chapterLabel, labels,
        ) {
            override fun getView(
                position: Int,
                convertView: android.view.View?,
                parent: android.view.ViewGroup,
            ): android.view.View {
                val v = super.getView(position, convertView, parent)
                val current = currentPos >= 0 && winStart + position == currentPos
                v.setBackgroundResource(
                    if (current) R.drawable.bg_chapter_current else 0,
                )
                v.findViewById<android.view.View>(R.id.chapterAccent).visibility =
                    if (current) android.view.View.VISIBLE else android.view.View.INVISIBLE
                val label = v.findViewById<TextView>(R.id.chapterLabel)
                label.setTextColor(getColor(if (current) R.color.accent else R.color.fg))
                label.setTypeface(
                    null,
                    if (current) android.graphics.Typeface.BOLD
                    else android.graphics.Typeface.NORMAL,
                )
                v.findViewById<android.view.View>(R.id.chapterNow).visibility =
                    if (current) android.view.View.VISIBLE else android.view.View.GONE
                v.findViewById<android.view.View>(R.id.chapterAsleep).visibility =
                    if (sleepRows?.contains(winStart + position) == true) android.view.View.VISIBLE
                    else android.view.View.GONE
                val name = allOrdered.getOrNull(winStart + position)
                val pic = v.findViewById<ImageView>(R.id.chapterPictureBtn)
                val hasPic = ChapterImagePreview.shouldShowListButton(
                    name != null && pictured.contains(name),
                )
                pic.visibility =
                    if (hasPic) android.view.View.VISIBLE else android.view.View.GONE
                pic.isFocusable = ChapterImagePreview.listButtonTakesFocus()
                pic.isFocusableInTouchMode = ChapterImagePreview.listButtonTakesFocus()
                pic.setOnClickListener {
                    if (name != null) openChapterPicture(name)
                }
                /* Bind the chapter tap on the row itself. ListView's
                   item click is dropped when a child is clickable, so
                   pictured rows used to open only from the mark. */
                v.setOnClickListener {
                    if (name != null) openChapter(name)
                }
                return v
            }
        }
        listAdapter = adapter
        listView.adapter = adapter

        settling = scrollToCurrent && relativeCurrent >= 0
        if (preserveScroll) {
            listView.setSelectionFromTop(keepPos, keepTop)
        } else if (settling) {
            val rel = relativeCurrent
            listView.post {
                listView.setSelectionFromTop(rel, (listView.height * 0.2f).toInt())
                settling = false
            }
        }

        listView.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(
                view: android.widget.AbsListView?,
                scrollState: Int,
            ) {}

            override fun onScroll(
                view: android.widget.AbsListView?,
                firstVisible: Int,
                visibleCount: Int,
                totalCount: Int,
            ) {
                if (expanding || !ChapterListFocus.mayGrow(settling) ||
                    allOrdered.isEmpty() || totalCount == 0
                ) return
                if (firstVisible <= EXPAND_NEAR && winStart > 0) {
                    expandUp(listView)
                } else if (
                    firstVisible + visibleCount >= totalCount - EXPAND_NEAR &&
                    winEnd < allOrdered.size
                ) {
                    expandDown(listView)
                }
            }
        })
    }

    private fun expandUp(listView: ListView) {
        if (expanding || winStart <= 0) return
        val adapter = listAdapter ?: return
        expanding = true
        try {
            val keepPos = listView.firstVisiblePosition
            val keepTop = listView.getChildAt(0)?.top ?: 0
            val newStart = maxOf(0, winStart - EXPAND_BY)
            val added = winStart - newStart
            if (added <= 0) return
            /* prepend without rebuilding: insert highest-index-first so
               positions stay correct as the list grows at 0 */
            adapter.setNotifyOnChange(false)
            for (i in (winStart - 1) downTo newStart) {
                adapter.insert(labelOf(allOrdered[i]), 0)
            }
            adapter.notifyDataSetChanged()
            winStart = newStart
            listView.setSelectionFromTop(keepPos + added, keepTop)
        } finally {
            expanding = false
        }
    }

    private fun expandDown(listView: ListView) {
        if (expanding || winEnd >= allOrdered.size) return
        expanding = true
        try {
            val newEnd = minOf(allOrdered.size, winEnd + EXPAND_BY)
            if (newEnd <= winEnd) return
            val adapter = listAdapter ?: return
            val toAdd = ArrayList<String>(newEnd - winEnd)
            for (i in winEnd until newEnd) toAdd.add(labelOf(allOrdered[i]))
            winEnd = newEnd
            adapter.setNotifyOnChange(false)
            adapter.addAll(toAdd)
            adapter.notifyDataSetChanged()
        } finally {
            expanding = false
        }
    }

    /* The kept listing with the chapters saved since folded in, or null when
       this has to be an ordinary load: not a live tick, nothing kept, or the
       listing changed under it in a way saved names cannot describe. Runs on
       IO. Anything that throws here falls back to the ordinary load rather
       than showing "Could not read" over a listing that was fine. */
    private fun liveChapters(liveTick: Boolean, folder: String, slug: String?): Chapters? {
        if (!liveTick || slug == null) return null
        val kept = keptListing ?: return null
        val live = LiveSaves.snapshot(folder, slug, from = liveApplied)
        if (live.generation != keptGeneration) return null
        return try {
            val ordered = if (live.added.isEmpty()) kept.ordered
            else Folder.withSaved(
                kept.ordered, live.added,
                DownloadStore.of(this).getChapterOrder(folder, slug),
            )
            val next = Chapters(
                ordered, kept.source, kept.translated,
                ChapterImages.picturedChapters(this, folder, slug),
            )
            keptListing = next
            liveApplied = live.total
            next
        } catch (e: Exception) { null }
    }

    private fun load(preserveScroll: Boolean = false, liveTick: Boolean = false) {
        val dirName = intent.getStringExtra("dir") ?: return finish()
        val status = findViewById<TextView>(R.id.statusText)
        val listView = findViewById<ListView>(R.id.chapterListView)
        val folder = getSharedPreferences("app", MODE_PRIVATE).getString("tree", null) ?: return finish()

        /* a live refresh landing on top of an in-flight one would just walk
           the folder twice — let the running one finish, then run once more.
           Dropping it outright lost the sort tap or settings close that
           asked while a slow walk was in flight: that walk then finished
           in the old order. */
        if (loading) {
            reloadKeepsScroll = if (reloadWanted) reloadKeepsScroll && preserveScroll else preserveScroll
            reloadWanted = true
            return
        }
        loading = true
        if (!loadedOnce) status.text = "Loading…"
        loadedOnce = true
        val slug = intent.getStringExtra("slug")
        /* ⇅ flips between reading order and newest-first (kept per novel) */
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        val descKey = "chSortDesc:${slug ?: dirName}"
        val sortBtn = findViewById<ImageView>(R.id.sortBtn)
        val newestFirst = prefs.getBoolean(descKey, false)
        sortBtn.setColorFilter(getColor(if (newestFirst) R.color.accent else R.color.fg))
        sortBtn.contentDescription =
            if (newestFirst) "Show oldest first" else "Show newest first"
        sortBtn.setOnClickListener {
            prefs.edit().putBoolean(descKey, !prefs.getBoolean(descKey, false)).apply()
            load()
        }
        lifecycleScope.launch {
          try {
            val chapters = withContext(Dispatchers.IO) {
                liveChapters(liveTick, folder, slug)?.let { return@withContext it }
                val before = slug?.let { LiveSaves.snapshot(folder, it, from = Int.MAX_VALUE) }
                val order = slug?.let {
                    try { DownloadStore.of(this@ChapterListActivity).getChapterOrder(folder, it) } catch (e: Exception) { null }
                } ?: emptyMap()
                /* the provider throws when the persisted grant is gone or a
                   cursor window overflows, and this coroutine has no handler:
                   an empty list is a screen, an exception is a crash */
                val got = try {
                    chapterNames(this@ChapterListActivity, Uri.parse(folder), dirName, order, slug)
                } catch (e: Exception) { null }
                keptListing = if (before != null) got else null
                keptGeneration = before?.generation ?: 0L
                liveApplied = before?.total ?: 0
                got
            } ?: run {
                status.text = "Could not read"
                showContinue(false)
                return@launch
            }
            val shownPictured = pictured
            pictured = chapters.pictured
            val desc = prefs.getBoolean(descKey, false)
            val ordered = chapters.ordered.let {
                if (desc) it.reversed() else it
            }
            if (ordered.isEmpty()) {
                status.text = "None found"
                showContinue(false)
                allOrdered = emptyList()
                return@launch
            }
            status.text = if (ordered.size == 1) "1 chapter" else "${ordered.size} chapters"
            /* Once per open. Every reload swept — including the live refresh
               every 5 s while this novel downloads — and each sweep is two
               queries per chapter plus a Slack lookup, uncoalesced, so on a
               long novel they piled up on top of each other. A different
               novel recreates this activity (onNewIntent), which resets it. */
            if (!slug.isNullOrEmpty() && !swept) {
                swept = true
                ChapterImages.autoSweep(
                    this@ChapterListActivity, folder, dirName, slug,
                    chapters.ordered,
                )
            }
            val lastRenderedCount = renderedCount
            renderedCount = ordered.size
            /* the chapter currently being read: highlighted and scrolled into
               view (at ~20% of the list height). The reader names the TTS
               chapter when ≡ opens this page; prefs are everyone else's
               source — see ChapterListFocus. */
            val lastName = ChapterListFocus.currentName(
                intent.getStringExtra("current"),
                slug?.let { ReaderActivity.resumeChapter(this@ChapterListActivity, it) },
            )
            val newCurrent = ChapterListFocus.indexIn(ordered, lastName)
            val continueBtn = findViewById<android.widget.Button>(R.id.continueBtn)
            val startName = if (newCurrent >= 0) ordered[newCurrent] else chapters.ordered.firstOrNull()
            if (!slug.isNullOrEmpty() && startName != null) {
                continueBtn.text = ChapterListFocus.continueLabel(
                    if (newCurrent >= 0) labelOf(startName) else null,
                )
                continueBtn.setOnClickListener { openChapter(startName, play = true) }
                showContinue(true)
            } else {
                showContinue(false)
            }
            /* swapping the adapter drops the scroll position; note where the
               list is sitting so a live refresh can put it back */
            val keepPos = listView.firstVisiblePosition
            val keepTop = listView.getChildAt(0)?.top ?: 0
            /* Chapters arriving underneath shouldn't move the reader's
               place in the list. Ascending, they land at the end and every
               index keeps its meaning — but newest-first PREPENDS them, so
               restoring the same index walked the list backwards by the
               number that arrived, visibly jumping every few seconds for
               the length of a download. Shift by how many appeared. */
            val grew = ordered.size - lastRenderedCount
            val shift = if (grew > 0 && desc) grew else 0

            val crumbs = slug?.let { SleepCrumbs.load(prefs, it) }
            val newSleepRows = crumbs?.let { (from, to) -> SleepCrumbs.range(ordered, from, to) }
            val sleepNote = findViewById<TextView>(R.id.sleepNote)
            if (crumbs != null && newSleepRows != null) {
                sleepNote.text = SleepCrumbs.note(crumbs.first, crumbs.second)
                sleepNote.visibility = android.view.View.VISIBLE
            } else {
                sleepNote.visibility = android.view.View.GONE
            }

            /* A live refresh during a download usually finds nothing new, or
               chapters added at the end. Rebuilding the adapter for either
               swapped every row and re-seated the scroll every 5 s — a visible
               flicker for the length of the download. Every row field getView
               reads (allOrdered, currentPos, sleepRows, pictured, winStart) is
               either unchanged here or updated below before any row redraws. */
            val adapter = listAdapter
            val sameShape = preserveScroll && adapter != null && allOrdered.isNotEmpty() &&
                desc == shownNewestFirst && newCurrent == currentPos && newSleepRows == sleepRows
            if (sameShape && ordered == allOrdered && chapters.pictured == shownPictured) {
                return@launch
            }
            /* Ascending only: newest-first puts new chapters at the top,
               which moves every index, so that takes the full path. */
            if (sameShape && !desc && adapter != null &&
                ChapterListFocus.appended(allOrdered, ordered) > 0
            ) {
                /* The window [winStart, winEnd) still names the same rows of
                   the longer list, so the adapter's labels stay true. */
                allOrdered = ordered
                val endBefore = winEnd
                val nearEnd =
                    listView.lastVisiblePosition + 1 >= adapter.count - EXPAND_NEAR
                if (nearEnd && ChapterListFocus.mayGrow(settling)) expandDown(listView)
                if (winEnd == endBefore && chapters.pictured != shownPictured) {
                    adapter.notifyDataSetChanged()
                }
                return@launch
            }

            allOrdered = ordered
            currentPos = newCurrent
            sleepRows = newSleepRows
            shownNewestFirst = desc
            /* keepPos is relative to the visible window. When newest-first
               prepends, slide the window by the same shift so the relative
               position still points at the same rows. */
            val keptWindow = if (preserveScroll && listAdapter != null && winEnd > winStart) {
                winStart = (winStart + shift).coerceIn(0, ordered.size)
                winEnd = (winEnd + shift).coerceIn(winStart, ordered.size)
                if (winEnd == winStart && ordered.isNotEmpty()) {
                    resetWindow(newCurrent)
                    false
                } else true
            } else {
                resetWindow(newCurrent)
                false
            }

            bindWindow(
                listView,
                preserveScroll = preserveScroll && keptWindow,
                scrollToCurrent = !preserveScroll || !keptWindow,
                keepPos = keepPos,
                keepTop = keepTop,
            )
          } finally {
            loading = false
            if (reloadWanted) {
                reloadWanted = false
                load(preserveScroll = reloadKeepsScroll)
            }
          }
        }
    }
}
