package dev.vtlinh.noveldownloader

/* The two decisions that decide whether chapters survive a run, kept apart
   from the I/O that surrounds them so they can be tested directly.

   Both used to live inline in DownloadEngine, wrapped in SAF calls, HTTP and
   a Context — which meant the only way to check them was to reason about
   them, and repeated rounds of reasoning kept getting them wrong in ways that
   deleted or misfiled chapters. They are pure functions over plain data here:
   same logic, same names, no Android. See RenumberTest / ListingTest. */

/* What counts as a chapter file. This lived in an Activity's companion, which
   meant touching it loaded the Activity and pulled in appcompat — so the one
   pattern that decides whether a file is visible to the reader, the dedupe
   and the surplus sweep could not be unit-tested at all. It is plain Kotlin
   here and every caller reads it directly. */
object ChapterName {

    /* accepts "Chapter 70.txt", "Chapter 70-71.txt" AND legacy names with a
       title suffix like "Chapter 70 - Hoan chinh van.txt". Deliberately does
       NOT accept a ".part" name — a half-written file must stay invisible. */
    val RE = Regex("Chapter (\\d+)(?:-(\\d+))?.*\\.txt")

    /* The name of the chapter at listing position `pos`, counted from 0: a
       chapter's position in the site's list is its number on disk. */
    fun at(pos: Int) = "Chapter ${pos + 1}.txt"

    fun isStored(name: String) = RE.matches(name.removeSuffix(".gz"))

    /* two filenames are the same chapter when their Chapter numbers
       agree (names may carry a title suffix). Number alone is too loose:
       the rename pass parks a dropped chapter as "Chapter 70 (unlisted).txt"
       beside the listed "Chapter 70.txt", and merged files are
       "Chapter 70-71.txt" — all three share a number while being different
       text. The range and any unlisted mark have to agree too. */
    fun same(a: String, b: String): Boolean {
        if (a == b) return true
        val ma = RE.find(a) ?: return false
        val mb = RE.find(b) ?: return false
        val na = ma.groupValues.getOrNull(1) ?: return false
        if (na != mb.groupValues.getOrNull(1)) return false
        if (ma.groupValues.getOrNull(2) != mb.groupValues.getOrNull(2)) return false
        fun marked(s: String) = s.contains("(unlisted")
        return marked(a) == marked(b)
    }
}

object Listing {

    /* What a page's chapter links are, and whether we had to guess.

       This is the single most consequential read in the app: the links, in
       this order, are the novel — position N names the file that holds
       chapter N, and every destructive pass compares what is on disk against
       exactly this list. It lived twice, inline and private, in the download
       and in the status check, which is how the two drifted apart. One copy,
       and a test can reach it — see RealPageTest, which runs it over real
       pages captured from both sites.

       `fellBack` means the site's own chapter-list container was not there
       (or held nothing) and these links came from reading the whole document
       instead, where the only chapter links are the "latest chapters" widget:
       a handful, in the wrong order. That is not a short listing, it is a
       different document, and nothing destructive may run against it.

       `preview` is a teaser the site is showing in place of the real chapter.
       The listing still carries it — positions and totals stay honest — but
       the download must not save it: a file on disk with the right URL is
       treated as settled forever, so the full text would never be fetched
       when it landed. */
    data class Link(val url: String, val text: String, val preview: Boolean = false)
    class Found(val links: List<Link>, val fellBack: Boolean)

    /* Bracketed labels and a handful of furniture phrases — not the bare
       word "preview", which is a real chapter title ("The Preview", "A
       Preview of War"). Vietnamese "xem trước" is accepted as a whole badge
       or inside brackets, not as a substring of "xem trước mắt". */
    private val PREVIEW_BRACKETS = Regex(
        """[(\[{【]\s*(?:preview|xem\s*trước)\s*[)\]}】]""",
        RegexOption.IGNORE_CASE,
    )
    private val PREVIEW_NOTICE = Regex(
        """this\s+chapter\s+is\s+a\s+preview|this\s+is\s+a\s+preview\s+chapter|preview\s+only|full\s+chapter\s+will\s+be|unlock\s+(?:the\s+)?full\s+chapter""",
        RegexOption.IGNORE_CASE,
    )

    fun markedPreview(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val n = t.lowercase()
        if (n == "preview" || n == "xem trước") return true
        if (PREVIEW_BRACKETS.containsMatchIn(n)) return true
        return t.length < 200 && PREVIEW_NOTICE.containsMatchIn(n)
    }

    /* CSS class tokens, not `max-image-preview` (a robots meta). */
    private fun classIsPreview(names: Iterable<String>): Boolean =
        names.any { raw ->
            val k = raw.lowercase()
            if ("max-image" in k) false
            else k == "preview" || k.startsWith("preview-") ||
                k.endsWith("-preview") || "-preview-" in k
        }

    /* The <a> itself, a badge beside it, or a class on the list item.
       The parent element's full text is not consulted: that parent is often
       the whole <ul>, and one sibling's "Preview" badge would then mark
       every chapter in the list. */
    fun linkIsPreview(a: org.jsoup.nodes.Element): Boolean {
        if (markedPreview(a.ownText()) || markedPreview(a.text())) return true
        if (classIsPreview(a.classNames())) return true
        if (a.children().any { markedPreview(it.ownText()) || markedPreview(it.text()) || classIsPreview(it.classNames()) }) {
            return true
        }
        if (a.siblingElements().any {
            markedPreview(it.ownText()) || markedPreview(it.text()) || classIsPreview(it.classNames())
        }) return true
        val item = a.closest("li") ?: a.parent() ?: return false
        if (item === a) return false
        return classIsPreview(item.classNames())
    }

    /* Inclusive index of the last chapter this run may fetch. The first
       listing-preview is included as a probe so the next run can pick it up
       when the full text is there; everything after is held. Empty → -1. */
    fun fetchThrough(preview: List<Boolean>): Int {
        val i = preview.indexOfFirst { it }
        return if (i < 0) preview.lastIndex else i
    }

    /* A fetched chapter page that is still a teaser. Heading and short
       notice lines only — the prose is not scanned for the word "preview",
       which is ordinary English.

       The listing's own badge is deliberately not an input: it is why a
       listing-preview is fetched as a probe at all, and a true here discards
       the file already saved under that name. Only the page can say whether
       the full text is up yet. */
    fun pageIsPreview(d: org.jsoup.nodes.Document, site: Site): Boolean {
        val headEl = site.chapterHeading(d)
        val heading = headEl?.text()?.trim().orEmpty()
        if (markedPreview(heading)) return true
        if (headEl != null && linkIsPreview(headEl)) return true
        val content = site.chapterContent(d) ?: return false
        if (classIsPreview(content.classNames())) return true
        val lines = content.wholeText().split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val window = (lines.take(8) + lines.takeLast(8)).distinct()
        return window.any { markedPreview(it) }
    }

    fun collect(d: org.jsoup.nodes.Document, site: Site, slug: String): Found {
        site.chapterList(d, slug)?.let { return Found(it, false) }
        fun scan(root: org.jsoup.nodes.Element, inList: Boolean): List<Link> {
            val out = ArrayList<Link>()
            for (a in root.select("a[href]")) {
                if (inList && !site.inListing(a)) continue
                val href = a.absUrl("href").substringBefore('#')
                if (href.isEmpty()) continue
                val path = WebAddress.path(href)
                /* Inside the site's list, being there is what identifies a
                   chapter; outside it there is no such evidence, so the
                   stricter URL test applies. */
                val isChapter =
                    if (inList) site.isChapterInList(path, slug)
                    else site.isChapterPath(path, slug)
                if (!isChapter) continue
                out.add(Link(href, a.text().trim(), linkIsPreview(a)))
            }
            return out
        }
        val scope = d.selectFirst(site.listScope)
        val inScope = if (scope == null) emptyList() else scan(scope, inList = true)
        /* Discovery order names every file, and on a site whose listing runs
           newest-first the DOCUMENT's order is the novel backwards — so the
           site says so (Site.listDescending) and the flip happens here, in
           the one place every consumer already reads the listing through.
           Everything downstream (positions, the resume splice, the surplus
           sweep) then sees the same oldest-first order the other sites
           serve natively. */
        if (inScope.isNotEmpty()) {
            return Found(if (site.listDescending) inScope.reversed() else inScope, false)
        }
        val loose = scan(d, inList = false)
        return Found(loose, loose.isNotEmpty())
    }

    /* Pages that reported "not there" and can be written off as the page
       count over-reading the pagination, rather than as holes in the listing.

       Everything forgiven is a page whose chapters are then treated as never
       having existed — and the dedupe deletes their files — so all three
       conditions matter:
         - nothing real after it, so it can only be past the end;
         - a contiguous run back to the last page that did load, so a 404
           island inside the book is never swallowed;
         - few enough to be a miscount. A tail of eleven 404s on a ninety-page
           novel is not an off-by-one, it is 550 chapters going quiet.

       `loaded` is the set of pages that actually returned content; page 1 is
       the novel page itself and is always considered loaded. Returns the
       pages that may be dropped from `missed` — empty means forgive nothing. */
    fun forgivableTailPages(
        missed: Set<Int>,
        gone: Set<Int>,
        loaded: Set<Int>,
        lastPage: Int,
    ): List<Int> {
        val lastReal = loaded.maxOrNull() ?: 1
        val forgivable = missed.filter { p ->
            p in gone && p > lastReal && ((lastReal + 1) until p).all { it in gone }
        }
        if (forgivable.isEmpty()) return emptyList()
        /* ONE page. The allowance used to scale with the novel — lastPage/20
           — which contradicts the reasoning right above it: an over-read is
           the pagination reporting one page too many, and that is one page
           whatever the novel's size, while the scaled version wrote off seven
           pages (326 chapters) on a 140-page book. The cost is not
           symmetrical. Forgiving too little leaves the listing incomplete,
           and everything destructive is already gated on that. Forgiving too
           much is what lets a status check — which renames and deletes but
           never downloads, so nothing self-corrects — delete hundreds of
           chapters and their paid translations. */
        return if (forgivable.size <= 1) forgivable else emptyList()
    }

    /* What a fetch of a listing page actually established about it.

       The distinction that matters is between "definitely not there" and "no
       answer": forgiveness is granted on the first and must never be granted
       on the second. `gone` is what forgiveness reads, and it used only ever
       to grow — so a page that answered 404 once and then merely timed out
       stayed "definitely missing" for the rest of the run, and its chapters
       and their paid translations were deleted on the strength of an answer
       that had since been contradicted by silence. A timeout is not evidence.

       The confirmation pass is the last word before forgiveness is decided,
       and in a status check there is no retry behind it at all — that pass
       renames and deletes but never downloads, so nothing self-corrects. */
    enum class Answer { PRESENT, MISSING, NO_ANSWER }

    fun answer(html: String?, status: Int): Answer = when {
        html != null -> Answer.PRESENT
        SiteHttp.isGone(status) -> Answer.MISSING
        else -> Answer.NO_ANSWER
    }

    /* Apply that to the two sets the listing walk carries. Returns true when
       the page turned out to be real, so the caller can go on to read it.

       `mayMarkMissing` is false for a pass that must not CREATE forgiveness,
       only withdraw it. The status check is one: it confirms every page still
       outstanding, not just the ones already reported missing, and it renames
       and deletes without ever downloading — so a page that failed pass one
       for some other reason (throttled, timed out) and answers 404 on the
       confirmation would otherwise become newly forgivable, and its fifty-odd
       chapters would be deleted along with their paid translations by a check
       that has nothing to put them back. Leaving it in `missed` makes the
       check refuse the novel instead, which is the safe direction and what
       the pass's own comment promises. A page already in `gone` stays there:
       it reported missing twice, which is the case forgiveness is for. */
    fun record(
        page: Int,
        a: Answer,
        gone: MutableSet<Int>,
        missed: MutableSet<Int>,
        mayMarkMissing: Boolean = true,
    ): Boolean {
        when (a) {
            Answer.PRESENT -> { gone.remove(page); missed.remove(page) }
            Answer.MISSING -> if (mayMarkMissing) gone.add(page)
            /* no evidence either way — it must not keep counting as proof */
            Answer.NO_ANSWER -> gone.remove(page)
        }
        return a == Answer.PRESENT
    }

    /* The first page we could not read. Chapters discovered before it are
       still at the positions they belong to; everything after it would be
       one slot early, so the run stops collecting there. */
    fun firstGap(missed: Set<Int>, lastPage: Int): Int = missed.minOrNull() ?: (lastPage + 1)
}

/* Which directory a novel writes into. Wrong in one direction it overwrites
   another novel's chapters; wrong in the other it builds a second folder
   beside a full one and re-downloads — and re-translates, at the API's price
   — a book that is already on disk. Both have happened. */
object Ownership {

    /* `name` is the folder to use. `stepAside` means we could not have it and
       took a disambiguated one. */
    data class Choice(val name: String, val stepAside: Boolean)

    /* Is `wanted` this novel's own folder?

       `owner` is the slug that claimed the name, `recordedDir` the directory
       this novel is on record as using, `myChapters` how many of its chapters
       the index holds, `indexKnowsOthers` whether the index holds ANY chapter
       of any other novel in this tree.

       A recorded directory is the whole answer when there is one. Without it
       the folder is ours if the index already holds our chapters (a library
       older than the column, sitting where it always has) — or if the index
       holds nobody else's either, which is what a reinstall on top of a
       restored folder looks like and is not somebody else's work. */
    /* Slug equality has to survive punctuation drift. The folder scan derives
       a slug from the folder NAME — "Library of Heaven's Path" sanitises and
       slugifies to "library-of-heaven-s-path" — while the site's own slug is
       "library-of-heavens-path". Compared as strings those are two different
       novels, so the app treated its own book as somebody else's, stepped
       aside into "Title (slug)" and downloaded and re-translated, at the
       API's price, a library already complete on disk. Letters and digits
       only; the Library screen keys its duplicate merge the same way, and the
       two must not drift apart. */
    fun normKey(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    fun sameSlug(a: String?, b: String) = a != null && normKey(a) == normKey(b)

    fun ours(
        slug: String,
        wanted: String,
        owner: String?,
        recordedDir: String?,
        myChapters: Int,
        indexKnowsOthers: Boolean,
    ): Boolean {
        /* The recorded directory FIRST — "the whole answer when there is one",
           as stated above, which an `owner == slug` test in front of it made
           untrue. Owning a name and living in it are different facts, and they
           come apart routinely: a novel downloaded untranslated lives in its
           Vietnamese folder for good (translatedFolder no longer renames it),
           while every later run computes the ENGLISH name from the cached
           title and asks about that one. A novel pushed off a colliding name
           is the same shape.

           Answering from the claim alone sent a run into a folder that was not
           there — a fresh EMPTY one was created and recorded. The run then
           downloaded nothing (the index still resolved into the real folder),
           the library pointed at the empty directory, and a translation pass
           found nothing done and re-submitted the whole novel to the API. */
        if (recordedDir != null) return recordedDir == wanted
        if (owner != null) return sameSlug(owner, slug)
        return myChapters > 0 || !indexKnowsOthers
    }

    /* The directory a novel is on record as using.

       Three answers in falling order of trust: what was actually recorded;
       the translated title, which IS the folder name for a novel downloaded
       with translation on; and last the name the title computes to, which is
       only a guess and only right for a library older than the recorded
       column.

       One definition because two call sites need it — the screens that hold
       just a slug and a title, and the compress pass working out which folders
       are ours. They had a copy each, verbatim, with a comment on one saying
       it was "the same chain" as the other. That is how the two drift. */
    fun recordedDir(
        recorded: String?,
        translatedTitle: String?,
        title: String,
        slug: String,
    ): String =
        recorded?.ifEmpty { null }
            ?: translatedTitle?.ifEmpty { null }
            ?: Extractor.folderName(title.ifEmpty { slug }, slug)

    /* Which folder a novel writes into once its English title is known.

       It PICKS one; it never renames one. Renaming the Vietnamese folder to
       the English title was a tidy idea that went wrong in every direction it
       could:

         - findFile matches on the display name alone, so the directory it
           found was not always this novel's. truyenfull serves the same title
           under two slugs, sanitising folds tone marks so "Thần Y" and
           "Thân Y" meet, and a folder the Library scan adopted is claimed
           under a slug invented from its name. Renaming somebody else's
           folder made its chapters look unclaimed, so this novel adopted
           them and paid to translate them, and the real owner was left
           pointing at a directory that no longer existed;
         - a rename that FAILED, and a rename recorded in the wrong order,
           each produced an empty folder beside a full one — the index still
           resolved into the old directory, so nothing re-downloaded while the
           translator saw an empty translated/ and re-sent the whole novel to
           the API;
         - and the check written to stop all of this ran sixty lines later,
           so it could only ever bless a rename that had already happened.

       A folder that already holds a novel keeps its name. Only a novel with
       no directory yet is given the English one, and creating a folder is not
       a rename — nothing existing is touched, so none of the above can
       happen. The cost is cosmetic: a book downloaded before translation was
       switched on keeps its Vietnamese folder name on disk. The Library and
       the reader show the English title either way; it comes from the titles
       cache, not from the directory. */
    fun translatedFolder(
        english: String,
        vietName: String,
        recordedDir: String?,
        vietIsOurs: Boolean,
        onDisk: (String) -> Boolean,
    ): String {
        /* the directory we are on record as using, while it is still there */
        if (recordedDir != null) return if (onDisk(recordedDir)) recordedDir else english
        /* no record: an earlier untranslated run's folder, if it is ours */
        if (vietIsOurs && onDisk(vietName)) return vietName
        return english
    }

    /* The full choice. `recordedDirOnDisk` and `wantedOccupied` are lambdas
       because answering them costs SAF calls — listing a folder of several
       thousand chapters is seconds — and neither is needed on the ordinary
       path where the folder is plainly ours. */
    fun choose(
        slug: String,
        wanted: String,
        alt: String,
        owner: String?,
        recordedDir: String?,
        myChapters: Int,
        indexKnowsOthers: Boolean,
        recordedDirOnDisk: () -> Boolean,
        wantedOccupied: () -> Boolean,
    ): Choice {
        if (ours(slug, wanted, owner, recordedDir, myChapters, indexKnowsOthers)) {
            return Choice(wanted, stepAside = false)
        }
        /* We own a folder under a different name — a suffix from a past
           collision, or the Vietnamese name a novel downloaded before
           translation was switched on keeps for good. Keep using it rather
           than recomputing our way back into somebody else's. */
        if (recordedDir != null && recordedDirOnDisk()) {
            return Choice(recordedDir, stepAside = false)
        }
        /* Claimed by US, and the directory we are on record as using is not
           there any more. The claim is then the best evidence left, so take
           the name: stepping aside would build a second folder beside our own
           and re-download the book into it. (`ours` used to answer this one
           before it ever looked at the recorded directory — the ordering that
           has just been reversed — so the case has to be caught here instead
           of falling through to the step-aside below.) */
        if (sameSlug(owner, slug)) {
            return Choice(wanted, stepAside = false)
        }
        /* Claimed, or unclaimed but already full: either way somebody else's
           work. The first of two colliding novels to run must not be able to
           claim, and then be evicted from, the folder it lives in. */
        if (owner != null || wantedOccupied()) {
            return Choice(alt, stepAside = true)
        }
        return Choice(wanted, stepAside = false)
    }
}

object Renumber {

    /* The number each chapter's HEADING carries — the line written inside
       the file, shown by the reader and read aloud — given the numbers the
       site printed (null where it printed none).

       An unnumbered entry after a numbered one takes the number before it:
       that is where the page puts an interlude or an author's note. A
       LEADING unnumbered entry has nothing before it, and the engine used
       to substitute a literal 0 — so a novel whose links carry no
       chapter-N slug at all (readnovel names chapters after their titles)
       had "Chapter 0:" written into every file in the book, and a prologue
       opened every novelfull novel as "Chapter 0". Position is the site's
       real answer everywhere else in this app; it is the answer here too. */
    fun headingNumbers(siteNums: List<Int?>): List<Int> {
        var last: Int? = null
        return siteNums.mapIndexed { i, n ->
            if (n != null) { last = n; n } else last ?: (i + 1)
        }
    }

    /* Index rows that point at a document. A blank URI is a row with no file
       behind it: clearUris leaves one for every chapter the re-listing did
       not find, and picture/Slack/fingerprint bookkeeping inserts them too. */
    fun locatedNames(cached: Map<String, String>): Set<String> =
        cached.filterValues { it.isNotEmpty() }.keys

    /* One entry in the site's listing: the page it came from, and the name
       its POSITION gives it. */
    data class Slot(val url: String, val want: String)

    /* from -> to moves, plus the pages to record for files that were matched
       by guesswork rather than by a recorded page. `linkNow` is the files
       already in the right place whose page simply wasn't recorded yet. */
    data class Plan(
        val pending: LinkedHashMap<String, String>,
        val claimedUrl: Map<String, String>,
        val linkNow: List<Pair<String, String>>,
    )

    /* A free name for a file standing where a listed chapter belongs, saying
       what it is. `taken` also covers the file's translation. */
    fun asideName(name: String, taken: (String) -> Boolean): String {
        val stem = name.removeSuffix(".txt")
        return (1..99).asSequence()
            .map { if (it == 1) "$stem (unlisted).txt" else "$stem (unlisted $it).txt" }
            .firstOrNull { !taken(it) } ?: "$stem (unlisted 99).txt"
    }

    private val CHAPTER_MARKS =
        listOf(ReadingSpot.LAST_CH, ReadingSpot.TTS_POS, ReadingSpot.SLEEP_FROM, ReadingSpot.SLEEP_TO)

    /* The saved reading, read-aloud and sleep spots of one novel that `moves` (old
       filename -> new) touches, with the value each should have now. `prefs`
       is every stored preference: see remapSavedSpot for why every spelling
       of the slug counts. The paragraph half is carried over as stored. */
    fun movedSpots(prefs: Map<String, *>, slug: String, moves: Map<String, String>): Map<String, String> {
        val key = Ownership.normKey(slug)
        val out = HashMap<String, String>()
        for ((k, v) in prefs) {
            val prefix = CHAPTER_MARKS.firstOrNull { k.startsWith(it) }
            if (prefix == null || v !is String || Ownership.normKey(k.removePrefix(prefix)) != key) continue
            val name = v.substringBefore('|')
            moves[name]?.let { out[k] = it + v.removePrefix(name) }
        }
        return out
    }

    /* A chapter as the site lists it: its number and the text of its link. */
    class Listed(val url: String, val want: String, val num: Int, linkText: String) {
        val title = titleKey(Extractor.cleanEncoding(linkText))
    }

    /* Letters and digits only: quotes, dashes and spaces are typed one way in a
       link and another in a file. Two numbers stay apart, so that "1/2" is not
       12. A title of nothing but signs is kept as it is. */
    private fun titleKey(heading: String): String {
        val title = Extractor.parseHeading(SiteStamps.strip(heading)).second.trim().lowercase()
        return title.replace(BETWEEN_NUMBERS, "\n").filter { it.isLetterOrDigit() || it == '\n' }.ifEmpty { title }
    }

    /* Which listed chapter each file holds, page -> filename, for files with
       no page on record: a library from before pages were recorded, one
       rebuilt after a reinstall, or a folder copied in. `firstLines` is each
       such file's heading.

       A file's NAME proves nothing. The site's own numbers and the positions
       files are named by look alike, and trusting one for the other recorded
       every file's neighbour. So the heading has to say it: by its title, with
       the same number, or 0, which is how an unnumbered chapter used to be
       written, or a number the title itself gives: a link like "Chapter 2962:
       Chapter 2960: Title" was once filed as 2960. Chapters that share a title
       are taken in order, and only when as many files hold it as the list has,
       each with its number. Where the heading or the list gives no title, it
       takes a number that one chapter alone has. What is left counts only for
       the file already standing in that chapter's place.

       `linked` is page -> filename for the pages whose file is known. Once
       nearly all of those have the right name, the files and the list number
       alike, and a file in its place with the right number and a title the
       list does not have is that chapter too: the site has changed the title
       since. A linked page is in the answer as well when a second file holds
       its chapter. */
    fun byHeading(
        listed: List<Listed>,
        firstLines: Map<String, String>,
        linked: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        class Held(val name: String, val num: Int, val title: String) {
            val place = PLACE.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()
        }
        val held = firstLines.map { (name, line) ->
            Held(name, Extractor.parseHeading(SiteStamps.strip(line)).first ?: 0, titleKey(line))
        }
        val heldAs = held.groupBy { it.title }
        val perNum = listed.groupingBy { it.num }.eachCount()
        val firstWithNum = listed.asReversed().associateBy { it.num }
        val titles = listed.mapTo(HashSet()) { it.title }
        /* a title that is some chapter's own says more than a number does */
        fun saysNoChapter(f: Held) = f.title.isEmpty() || f.title !in titles
        /* Whether the number alone can say that `f` is the untitled chapter
           `ch`. A file named by the number in its own heading was named after
           the site's number, not its position. Without that the two may have
           been numbered by different rules, so a title nobody lists, or a
           chapter that has a file already, is a reason to doubt it. An extra
           carries the number of the chapter before it, so of several with one
           number only the first can be meant by it. */
        fun numberTells(ch: Listed, f: Held): Boolean {
            if (f.place != f.num) return f.title.isEmpty() && perNum[ch.num] == 1 && ch.url !in linked
            val own = TITLE_NUM.find(f.title)?.groupValues?.get(1)?.toIntOrNull()
            if (own != null && own != ch.num) return false
            return if (f.title.isEmpty()) perNum[ch.num] == 1 else firstWithNum[ch.num] === ch
        }
        val out = HashMap<String, String>()
        for ((title, chapters) in listed.groupBy { it.title }) {
            val files = heldAs[title].orEmpty()
            if (title.isEmpty()) {
                val byNum = held.filter(::saysNoChapter).groupBy { it.num }
                for (ch in chapters) {
                    val file = byNum[ch.num]?.singleOrNull() ?: continue
                    if (numberTells(ch, file)) out[ch.url] = file.name
                }
                continue
            }
            if (files.size != chapters.size || (files.size > 1 && files.any { it.place == null })) continue
            val pairs = chapters.zip(files.sortedBy { it.place })
            val ownNum = TITLE_NUM.find(title)?.groupValues?.get(1)?.toIntOrNull()
            if (pairs.all { (ch, f) -> f.num == ch.num || (files.size == 1 && (f.num == 0 || ownNum == ch.num)) }) {
                for ((ch, f) in pairs) out[ch.url] = f.name
            }
        }
        val taken = out.values.toHashSet()
        val byName = held.associateBy { it.name }
        val listedByNum = listed.groupBy { it.num }
        /* nine in ten */
        val numbersAgree = 10 * listed.count { (linked[it.url] ?: out[it.url]) == it.want } >= 9 * listed.size
        for (ch in listed) {
            if (ch.url in out) continue
            val there = byName[ch.want]?.takeIf { it.name !in taken && it.num == ch.num } ?: continue
            /* a run of unnumbered extras all carry the number before them */
            val could = listedByNum.getValue(ch.num)
                .filter { it.title == there.title || it.title.isEmpty() || there.title.isEmpty() || (numbersAgree && there.title !in titles) }
            if (could.singleOrNull() === ch) out[ch.url] = there.name
        }
        return out
    }

    /* For OldFormats: why byHeading left files out, as totals. */
    fun whyUnmatched(listed: List<Listed>, firstLines: Map<String, String>, matched: Collection<String>): Map<String, Int> {
        val titles = listed.groupBy { it.title }
        val held = firstLines.values.groupingBy(::titleKey).eachCount()
        return (firstLines - matched.toSet()).values.groupingBy { line ->
            val title = titleKey(line)
            val same = titles[title].orEmpty()
            when {
                title.isEmpty() -> "untitled"
                same.isEmpty() -> "titleNotListed"
                same.size != held[title] -> "titleShared"
                else -> "numberDiffers"
            }
        }.eachCount()
    }

    private val TITLE_NUM = Regex("""^(?:end)?chapter(\d+)""")   // of a titleKey; "_End" before it marks a last chapter
    private val BETWEEN_NUMBERS = Regex("""(?<=\d)[^\p{L}\p{N}]+(?=\d)""")
    private val PLACE = Regex("""Chapter (\d+)\.txt""")

    /* `found` (page -> filename) without the moves that would push out a file
       in `unplaced`, or one that has to stay for that reason. Such a file is
       most likely a chapter nobody could name, and pushed out of the numbering
       it would be downloaded, and paid for, again. */
    fun withoutPushing(found: Map<String, String>, wants: Map<String, String>, unplaced: Set<String>): Map<String, String> {
        val out = HashMap(found)
        val mover = found.keys.associateBy { wants[it] }
        val staying = ArrayDeque(unplaced)
        while (staying.isNotEmpty()) {
            val url = mover[staying.removeFirst()] ?: continue
            val name = out[url] ?: continue
            if (name == wants[url]) continue
            out.remove(url)
            staying.add(name)
        }
        return out
    }

    /* Work out what has to move.

       `byUrl` is page -> filename for every file whose page we recorded, and
       `recognised` the same for files known by their heading (see byHeading).

       Walked last chapter first, so a shift upwards frees each target before
       the chapter below it needs it. */
    fun plan(inSiteOrder: List<Slot>, byUrl: Map<String, String>, recognised: Map<String, String> = emptyMap()): Plan {
        val pending = LinkedHashMap<String, String>()
        val claimedUrl = HashMap<String, String>()
        val linkNow = ArrayList<Pair<String, String>>()
        for (ch in inSiteOrder.asReversed()) {
            val recorded = byUrl[ch.url]
            val have = recorded ?: recognised[ch.url] ?: continue
            if (have != ch.want) {
                pending[have] = ch.want
                if (recorded == null) claimedUrl[have] = ch.url
            } else if (recorded == null) {
                linkNow.add(have to ch.url)
            }
        }
        return Plan(pending, claimedUrl, linkNow)
    }
}
