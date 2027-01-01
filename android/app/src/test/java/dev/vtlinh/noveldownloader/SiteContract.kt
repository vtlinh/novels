package dev.vtlinh.noveldownloader

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/* The contract every supported site has to satisfy, run against that site's
   own captured pages.

   Site knowledge used to be spread over four files — the adapter, a shared
   author heuristic, a title chain written out three times in the engine, and
   one combined list of every site's chapter selectors in Extractor. A
   selector added for one site changed what the others extracted, and no test
   could say which site was wrong because none of them tested a site.

   Now: one class per site, one test class per site, and this contract in
   common. A new site subclasses it, points at its own fixtures, and cannot be
   added without answering every question the engine will ask it. */
abstract class SiteContract {

    abstract val site: Site

    /* ---- fixtures for THIS site ---- */

    private fun rows(file: String): List<List<String>> =
        javaClass.getResourceAsStream("/pages/${site.name}/$file")!!
            .use { it.readBytes().toString(Charsets.UTF_8) }
            .lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("site\t") }
            .map { it.split("\t") }
            .filter { it[0] == site.name }
            .toList()

    protected fun page(path: String) = Manifests.page(path)

    protected val novels by lazy { rows("manifest.tsv").filter { it[4] == "novel" } }
    protected val chapters by lazy { rows("chapters.tsv") }

    /* The page a novel's chapter list is read from: the novel page itself,
       or — for a site that keeps the list on a page of its own
       (Site.listingUrl) — that page's capture, named in the manifest's
       ninth column. */
    protected fun listingDoc(r: List<String>): org.jsoup.nodes.Document {
        val file = r.getOrNull(8)?.ifEmpty { null } ?: return Jsoup.parse(page(r[1]), r[3])
        val (base, slug) = site.normalize(r[3])
        return Jsoup.parse(page(file), site.listingUrl(base, slug) ?: r[3])
    }

    /* ---- the contract ---- */

    /* A site that serves each book as one file has no chapter pages to
       capture, and owes none; every other site does. RealPageTest holds a
       chapter site to its hundred book pages, and a file site is held to
       them here, since that sweep reads only chapter lists. */
    @Test
    fun `the site has fixtures to be judged against`() {
        assertTrue("${site.name}: no novel pages captured", novels.size >= 20)
        if (site.servesFiles) {
            assertTrue("${site.name}: 100+ book pages captured, got ${novels.size}", novels.size >= 100)
        }
        assertEquals(
            "${site.name}: " + if (site.servesFiles) "chapter pages captured for a site that serves files"
            else "no chapter pages captured",
            !site.servesFiles,
            chapters.isNotEmpty(),
        )
    }

    /* The two answers about book files agree: a site that says it serves
       them offers one on every captured book page, and a site that serves
       chapters never offers one. The engine takes the file path on the
       first answer alone, so a page without a file would stop the
       download, and the status checks skip the book on it, so a chapter
       site claiming it would never be checked again. */
    @Test
    fun `a book file is offered exactly when the site serves files`() {
        for (r in novels) {
            val req = site.bookFile(Jsoup.parse(page(r[1]), r[3]))
            assertEquals("${r[1]}: book file offered", site.servesFiles, req != null)
            if (req != null) {
                assertTrue("${r[1]}: ${req.url} is not this site's", site.matches(req.url))
                assertTrue("${r[1]}: the request sends nothing", req.form.isNotEmpty())
            }
        }
    }

    /* `english` decides whether a download is translated, which is paid for:
       wrong one way the novel is never translated, wrong the other the
       reader pays to have English put into English. */
    @Test
    fun `it says which language its pages are in`() {
        for (r in novels) {
            val text = Jsoup.parse(page(r[1]), r[3]).text()
            assertEquals("${r[1]}: language", if (site.english) "en" else "vi", Voices.detect(text))
        }
    }

    @Test
    fun `it claims its own urls and no others`() {
        for (r in novels.take(5)) assertTrue("${site.name} must match ${r[3]}", site.matches(r[3]))
        for (other in Sites.all) {
            if (other.name == site.name) continue
            for (r in novels.take(5)) {
                assertFalse(
                    "${other.name} must not claim ${site.name}'s url ${r[3]}",
                    other.matches(r[3]),
                )
            }
        }
    }

    /* The browser's start screen lists every supported site by name, so a
       site that declares a host it does not claim would put a dead entry on
       that screen, and one whose captured pages come from a host it never
       declares would be unreachable from it. */
    @Test
    fun `it declares the hosts it serves, and claims every one of them`() {
        assertTrue("${site.name}: declares no hosts", site.hosts.isNotEmpty())
        for (h in site.hosts) {
            assertFalse("${site.name}: host \"$h\" should be bare, not a url", h.contains("/"))
            assertTrue(
                "${site.name}: declares $h but does not claim https://$h/",
                site.matches("https://$h/"),
            )
        }
        /* ...and the hosts the corpus was actually captured from are among
           them, give or take the www the sites redirect between */
        for (r in novels) {
            val host = java.net.URI(r[3]).host.orEmpty().removePrefix("www.")
            assertTrue(
                "${site.name}: captured from $host, which it does not declare",
                site.hosts.any { it.removePrefix("www.") == host },
            )
        }
    }

    /* Each declared host is a row on the start screen, and www.x and x are
       one site to the reader: declaring both listed gutenberg.org twice. The
       bare host still works without being declared — `matches` claims it. */
    @Test
    fun `it declares each host once, not with and without www`() {
        val bare = site.hosts.map { it.removePrefix("www.") }
        assertEquals(
            "${site.name}: declares the same host with and without www",
            bare.distinct(), bare,
        )
    }

    /* The start screen prints it under the site's name, on one line beside
       the language chip and cut off past its end. 45 characters is an
       estimate of what fits on a phone held upright, not a measurement. */
    @Test
    fun `it describes itself in one short line`() {
        assertTrue("${site.name}: blank blurb", site.blurb.isNotBlank())
        assertTrue(
            "${site.name}: blurb is over 45 characters, too long for one line",
            site.blurb.length <= 45 && '\n' !in site.blurb,
        )
    }

    /* Letters and digits only — the key the app matches a novel's records
       by (Ownership.normKey). standardebooks' slug is a path of two or
       three segments, and a slug cannot hold the "/" between them. */
    private fun mentions(url: String, slug: String) =
        Ownership.normKey(url).contains(Ownership.normKey(slug))

    /* normalize is how every later step addresses the novel — a base to page
       through and a slug that names its folder for life. */
    @Test
    fun `normalize round-trips every captured novel url`() {
        for (r in novels) {
            val (base, slug) = site.normalize(r[3])
            assertTrue("${r[3]}: empty slug", slug.isNotEmpty())
            assertTrue("${r[3]}: base does not contain the slug", mentions(base, slug))
            assertTrue("${r[3]}: base is not a url", base.startsWith("https://"))
            /* idempotent: normalizing the base must give the same answer, or a
               second run addresses the novel differently from the first */
            assertEquals("${r[3]}: not idempotent", Pair(base, slug), site.normalize(base))
        }
    }

    @Test
    fun `page one of the listing is addressable and distinct from page two`() {
        assumeFalse("no chapter list on a site that serves files", site.servesFiles)
        for (r in novels.take(10)) {
            val (base, slug) = site.normalize(r[3])
            val p2 = site.listPageUrl(base, slug, 2)
            val p3 = site.listPageUrl(base, slug, 3)
            assertTrue("${r[3]}: page 2 url does not mention the novel", mentions(p2, slug))
            assertTrue("${r[3]}: page 2 and 3 are the same url", p2 != p3)
        }
    }

    /* Measured at capture time by a script that does not use this parser, so
       these are cross-checks rather than echoes.

       DISTINCT links, not the raw count. A site is free to print the same
       chapter twice in its own list, and truyenfullmoi does: three of its
       captured pages list a run of chapters a second time, one of them eight
       of them. The engine keys chapters by href and so sees the novel the
       distinct set describes — counting the repeats would hold the parser to
       a number the app never works with. */
    @Test
    fun `the chapter count in the listing container matches what was measured`() {
        assumeFalse("no chapter list on a site that serves files", site.servesFiles)
        for (r in novels) {
            val (_, slug) = site.normalize(r[3])
            val found = Listing.collect(listingDoc(r), site, slug)
            assertFalse("${r[1]}: fell back to the whole document", found.fellBack)
            assertEquals(
                "${r[1]}: chapters in container",
                r[6].toInt(),
                found.links.map { it.url }.distinct().size,
            )
        }
    }

    @Test
    fun `the page count matches what was measured`() {
        assumeFalse("no chapter list on a site that serves files", site.servesFiles)
        for (r in novels) {
            val expected = r[7].ifEmpty { null }?.toInt() ?: continue
            val (_, slug) = site.normalize(r[3])
            assertEquals(
                "${r[1]}: max page",
                expected,
                site.maxPage(listingDoc(r), slug),
            )
        }
    }

    /* The engine fetches the list from wherever the site says it is, so a
       site that names a separate page owes a capture of it for every novel,
       and one that does not must not have the column filled in — that
       capture would be judged in place of the page the engine really
       reads. */
    @Test
    fun `the chapter list is captured from the page the engine reads it from`() {
        assumeFalse("no chapter list on a site that serves files", site.servesFiles)
        for (r in novels) {
            val (base, slug) = site.normalize(r[3])
            val separate = site.listingUrl(base, slug) != null
            val captured = !r.getOrNull(8).isNullOrEmpty()
            assertEquals(
                "${r[1]}: " + if (separate) "the chapter list's own page was not captured"
                else "a listing capture is named, but the novel page is the list",
                separate,
                captured,
            )
        }
    }

    @Test
    fun `finished and ongoing novels are told apart as measured`() {
        for (r in novels) {
            val expected = r[5].ifEmpty { null }?.toBoolean() ?: continue
            assertEquals(
                "${r[1]}: completed",
                expected,
                site.isCompleted(Jsoup.parse(page(r[1]), r[3])),
            )
        }
    }

    /* The title names the folder the novel lives in for good, so a site that
       cannot read one off its own page has no business being supported. */
    @Test
    fun `every captured novel page yields a title`() {
        for (r in novels) {
            val t = site.title(Jsoup.parse(page(r[1]), r[3]))
            assertTrue("${r[1]}: no title", !t.isNullOrBlank())
            assertTrue(
                "${r[1]}: title \"$t\" does not sanitise to a usable folder name",
                Extractor.sanitize(t!!).isNotEmpty(),
            )
        }
    }

    /* The chapter-list header shows author / genres / description scraped
       from the same page. Not every host prints every field (alternative
       names are often missing), but a page that yields neither an author
       nor a description has nothing useful for that header — and across the
       captured corpora every novel page has at least one of the two. */
    @Test
    fun `every captured novel page yields author or description`() {
        /* A book saved from its file takes both from the file wherever the
           page has none, and bdebooks prints neither for a magazine issue. */
        assumeFalse("the book file fills what the page leaves out", site.servesFiles)
        for (r in novels) {
            val doc = Jsoup.parse(page(r[1]), r[3])
            val author = site.author(doc)
            val desc = site.description(doc)
            assertTrue(
                "${r[1]}: no author and no description",
                !author.isNullOrBlank() || !desc.isNullOrBlank(),
            )
        }
    }

    /* The novel page shows this as the stars until the user rates the novel,
       and the Library sorts and the picture filter judge by it — so a rating
       read where the page printed none, or none read where it printed one,
       is a wrong star count on screen. Measured into the manifest's tenth
       column by tools/measure-ratings.py from the raw HTML; every row owes
       the column, blank where the page has no rating, so a site cannot skip
       the question by having been captured before it was asked. */
    @Test
    fun `the rating matches what was measured`() {
        for (r in novels) {
            assertTrue("${r[1]}: rating column not measured", r.size > 9)
            val measured = r[9].ifEmpty { null }?.toDouble()
            val read = site.rating(Jsoup.parse(page(r[1]), r[3]))
            if (measured == null) {
                assertEquals("${r[1]}: rating read where the page prints none", null, read)
            } else {
                assertNotNull("${r[1]}: rating $measured not read", read)
                assertEquals("${r[1]}: rating", measured, read!!, 0.051)
            }
        }
    }

    /* Genres are what the info header lists under "Genre". Null is fine for
       a host that does not print them; an empty string is a bug in the
       scraper (it found the field and then wiped it). */
    @Test
    fun `genres are either absent or non-empty`() {
        for (r in novels) {
            val g = site.genres(Jsoup.parse(page(r[1]), r[3]))
            if (g != null) assertTrue("${r[1]}: empty genres", g.isNotBlank())
        }
    }

    /* ...and it must be the NOVEL's name, not the page's.
       "Yields a non-empty title" was too weak to be worth much: novelfull.net
       wraps its og:title in "Read <title> novel online free - NovelFull", and
       that sanitises to something non-empty perfectly well. It would have
       become the folder name for every novel captured from that host — and
       the recorded directory is never recomputed, so permanently. I caught it
       by reading the live page, which is precisely the method this corpus
       exists to replace.
       A site's own brand appearing in a novel's title is the giveaway, and
       `name` already is that word for every adapter here. */
    @Test
    fun `the site's own branding never ends up in a novel's title`() {
        for (r in novels) {
            val t = site.title(Jsoup.parse(page(r[1]), r[3])) ?: continue
            val key = t.lowercase().filter { it.isLetterOrDigit() }
            assertFalse(
                "${r[1]}: title \"$t\" carries the site's own name — that is page " +
                    "furniture, and it would be the novel's folder name for good",
                key.contains(site.name.lowercase()),
            )
        }
    }

    /* A blunt backstop for furniture that does not happen to name the site.
       Measured across the captured corpus: novelfull sits at exactly 1.00 on
       all 100 pages and truyenfull's median is 1.00, with one genuine 2.42
       (a title carrying a parenthetical alternate name). The wrapped
       novelfull.net title scores 1.80. */
    @Test
    fun `a title is not padded out with words the slug has never heard of`() {
        for (r in novels) {
            val t = site.title(Jsoup.parse(page(r[1]), r[3])) ?: continue
            val (_, slug) = site.normalize(r[3])
            /* gutenberg's slug is a catalogue number: it names no words */
            if (slug.none { it.isLetter() }) continue
            val tk = t.lowercase().filter { it.isLetterOrDigit() }.length
            val sk = slug.lowercase().filter { it.isLetterOrDigit() }.length.coerceAtLeast(1)
            assertTrue(
                "${r[1]}: title \"$t\" is ${"%.1f".format(tk.toDouble() / sk)}x the length of " +
                    "its slug — that reads as page furniture rather than a name",
                tk.toDouble() / sk <= 2.5,
            )
        }
    }

    /* ---- chapter pages ---- */

    /* Judged against the container's size as measured at capture time, not
       a fixed floor: a book's dedication is a real chapter of 116
       characters (americanliterature's Father Goriot), and a floor of 200
       would have called it empty. */
    @Test
    fun `every captured chapter page yields its prose`() {
        for (r in chapters) {
            val doc = Jsoup.parse(page(r[1]), r[2])
            val el = site.chapterContent(doc)
            assertNotNull("${r[1]}: no chapter container found", el)
            val len = el!!.text().trim().length
            assertTrue("${r[1]}: chapter container is empty", len > 0)
            assertTrue(
                "${r[1]}: chapter container holds $len chars of the ${r[6]} measured",
                len >= r[6].toInt() / 2,
            )
        }
    }

    @Test
    fun `every captured chapter page yields a heading`() {
        for (r in chapters) {
            val doc = Jsoup.parse(page(r[1]), r[2])
            val el = site.chapterHeading(doc)
            assertNotNull("${r[1]}: no chapter heading found", el)
            assertTrue("${r[1]}: heading is empty", el!!.text().trim().isNotEmpty())
        }
    }

    /* The saved file's heading has to carry the number the app asked for, not
       the one the page prints — a file is named by its POSITION in the listing
       and the two differ whenever a site's numbering has drifted. */
    @Test
    fun `a chapter is written under the number it was asked for`() {
        for (r in chapters) {
            val asked = (r[5].toIntOrNull() ?: 1) + 500
            val out = Extractor.parseChapter(Jsoup.parse(page(r[1]), r[2]), "", asked, site)
            assertTrue(
                "${r[1]}: heading is \"${out.lineSequence().first()}\"",
                out.lineSequence().first().startsWith("${site.headingWord} $asked"),
            )
        }
    }

    /* A file with no page on record is known by its heading alone (see
       Renumber.byHeading), so the heading written from a chapter's page has to
       find that chapter in the list on the novel's page, and no other. Under
       a name that says nothing a heading without a title finds none. */
    @Test
    fun `a saved chapter is never taken for another in the site's list`() {
        val pages = chapters.associateBy { it[2] }
        var found = 0
        var asked = 0
        for (r in novels) {
            val doc = listingDoc(r)
            val links = Listing.collect(doc, site, site.normalize(r[3]).second).links
            if (links.none { it.url in pages }) continue
            val nums = Renumber.headingNumbers(
                links.map { site.chapterNumFromUrl(it.url) ?: Extractor.parseHeading(it.text).first },
            )
            val listed = links.mapIndexed { i, l -> Renumber.Listed(l.url, ChapterName.at(i), nums[i], l.text) }
            for ((i, l) in links.withIndex()) {
                val page = pages[l.url] ?: continue
                val saved = Extractor.parseChapter(Jsoup.parse(page(page[1]), l.url), l.text, nums[i], site)
                val heading = saved.lineSequence().first()
                asked++
                for (name in listOf("Chapter 9000.txt", ChapterName.at(i))) {
                    val match = Renumber.byHeading(listed, mapOf(name to heading))
                    if (match.isNotEmpty()) assertEquals(page[1], mapOf(l.url to name), match)
                    if (match.isNotEmpty() && name == ChapterName.at(i)) found++
                }
            }
        }
        assertTrue("none of $asked chapters was found in its place", asked == 0 || found > 0)
    }

    /* A chapter url that the site numbers has to read back as that number,
       since it goes into the saved heading. Sites that number nothing answer
       null, which is fine. */
    @Test
    fun `a chapter url either yields the printed number or nothing`() {
        var read = 0
        for (r in chapters) {
            val printed = r[5].toIntOrNull() ?: continue
            val n = site.chapterNumFromUrl(r[2]) ?: continue
            /* A SUB-CHAPTER cannot be asked of a url. novelfull prints
               "Book 2: Chapter 9.1" and renders it as ".../book-2-chapter-91-…",
               so the url says 91 and the page says 9.1 — and from the url
               alone those two are indistinguishable. One fixture in the
               corpus is like this, which is exactly why it is in the corpus.
               The engine already handles the case where a url reads back a
               number the page disagrees with: the chapter is named by its
               POSITION in the listing, not by either number. */
            val heading = site.chapterHeading(Jsoup.parse(page(r[1]), r[2]))?.text().orEmpty()
            if (Regex("\\d+\\.\\d+").containsMatchIn(heading)) continue
            read++
            assertEquals("${r[2]}: url number disagrees with the printed one", printed, n)
        }
        /* The reader has to have been THOUGHT ABOUT, which is not the same as
           having to answer. A site whose urls do carry the printed number
           must read it — that is what `read > 0` catches, an adapter that
           simply forgot. But a site whose urls carry something else must be
           free to say so: freewebnovel.com files a chapter under its
           POSITION ("/chapter-24" on a page printing "Chapter 40"), and a
           reader there would be wrong on 7% of chapters, in the heading of
           the saved file and in the only input to the legacy rename guess.
           Answering null for every url is that site's correct answer — so
           accept it, but only when it is EVERY url, never a selective
           silence on the ones that would have disagreed. */
        val silent = chapters.all { site.chapterNumFromUrl(it[2]) == null }
        assertTrue(
            "${site.name}: chapterNumFromUrl read no url at all, and did not " +
                "consistently decline either — a site either reads its urls or does not",
            read > 0 || silent,
        )
    }

    /* The listing's own pagination sits inside the chapter-list container on
       at least one supported site, and reading a page link as a chapter puts
       every chapter after it one position out. */
    @Test
    fun `the listing's own pagination is not mistaken for a chapter`() {
        assumeFalse("no chapter list on a site that serves files", site.servesFiles)
        for (r in novels.take(20)) {
            val (base, slug) = site.normalize(r[3])
            for (p in 2..4) {
                val path = java.net.URI(site.listPageUrl(base, slug, p)).path ?: continue
                assertFalse(
                    "${site.name}: page-$p link reads as a chapter",
                    site.isChapterInList(path, slug),
                )
            }
        }
    }
}
