package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* Which links on a listing page count as chapters. Getting this wrong doesn't
   fail loudly — it inserts an entry that isn't a chapter, or drops one that
   is, and since positions name files every chapter after it is renamed onto
   its neighbour. */
class SitesTest {

    private val truyenfull = Sites.all.first { it.name == "truyenfull" }
    private val novelfull = Sites.all.first { it.name == "novelfull" }

    @Test
    fun `english only offers no vietnamese site but still answers for one`() {
        val offered = Sites.offered(englishOnly = true)
        assertTrue(offered.isNotEmpty() && offered.all { it.english })
        assertEquals(Sites.all.filter { it.english }, offered)
        assertFalse(truyenfull in offered)
        assertEquals(truyenfull, Sites.forUrl("https://truyenfull.today/tu-tien/"))
    }

    @Test
    fun `without english only every site is offered`() {
        assertEquals(Sites.all, Sites.offered(englishOnly = false))
    }

    @Test
    fun `a truyenfull chapter path is in the listing`() {
        assertTrue(truyenfull.isChapterInList("/tu-tien/chuong-100/", "tu-tien"))
    }

    /* The pagination block sits INSIDE the chapter-list container, and its
       "page 1" link is the novel's own canonical URL. That is not /trang-N,
       so it was collected as a chapter — one bogus entry mid-listing, and
       every chapter after it a position out of place, on any novel past one
       listing page. */
    @Test
    fun `the novels own canonical url is not a chapter`() {
        assertFalse(
            "the pagination link back to page 1 must not read as a chapter",
            truyenfull.isChapterInList("/tu-tien/", "tu-tien"),
        )
    }

    @Test
    fun `listing page links are not chapters`() {
        assertFalse(truyenfull.isChapterInList("/tu-tien/trang-5/", "tu-tien"))
    }

    @Test
    fun `another novels path is not a chapter of this one`() {
        assertFalse(truyenfull.isChapterInList("/khac-truyen/chuong-1/", "tu-tien"))
    }

    @Test
    fun `novelfull chapter paths are title slugs not numbers`() {
        assertTrue(
            "novelfull chapter urls are title slugs, which is why the listing container is trusted",
            novelfull.isChapterInList("/the-mech-touch/chapter-1-a-title.html", "the-mech-touch"),
        )
    }

    @Test
    fun `novelfull canonical url is not a chapter`() {
        assertFalse(novelfull.isChapterInList("/the-mech-touch.html", "the-mech-touch"))
    }

    @Test
    fun `truyenfull urls normalise to the novel base and slug`() {
        val (base, slug) = truyenfull.normalize("https://truyenfull.today/tu-tien/chuong-100/")
        assertEquals("tu-tien", slug)
        assertEquals("https://truyenfull.today/tu-tien/", base)
    }

    @Test
    fun `novelfull urls normalise to the novel base and slug`() {
        val (base, slug) = novelfull.normalize("https://novelfull.com/the-mech-touch.html?page=3")
        assertEquals("the-mech-touch", slug)
        assertEquals("https://novelfull.com/the-mech-touch.html", base)
    }

    @Test
    fun `a chapter number is read from the url`() {
        assertEquals(100, truyenfull.chapterNumFromUrl("https://truyenfull.today/tu-tien/chuong-100/"))
    }

    /* The info screen shows the host the novel was fetched from. Using the
       adapter name would collapse novelfull.com and novelfull.net, which
       keep a novel on whichever host it was found. */
    @Test
    fun `the website is the host the url was fetched from`() {
        assertEquals(
            "novelfull.com",
            Sites.website("https://novelfull.com/the-mech-touch.html"),
        )
        assertEquals(
            "novelfull.net",
            Sites.website("https://novelfull.net/the-mech-touch.html"),
        )
        assertEquals(
            "truyenfull.today",
            Sites.website("https://truyenfull.today/tu-tien/"),
        )
        assertEquals(
            "truyenfull.live",
            Sites.website("https://truyenfull.live/tu-tien/"),
        )
        assertEquals(
            "truyenfullmoi.com",
            Sites.website("https://www.truyenfullmoi.com/so-13-pho-mink.1666/"),
        )
        assertEquals(
            "read-novel.com",
            Sites.website("https://read-novel.com/novel766-the-mech-touch.html"),
        )
        assertEquals(
            "freewebnovel.com",
            Sites.website("https://freewebnovel.com/novel/the-kings-avatar"),
        )
        assertEquals(
            "vivutruyen2.net",
            Sites.website("https://vivutruyen2.net/nam-lan-mat-con/"),
        )
        /* URI keeps the host's own case; skip lowercasing and www. stays. */
        assertEquals(
            "novelfull.com",
            Sites.website("https://WWW.NovelFull.COM/the-mech-touch.html"),
        )
    }

    @Test
    fun `a folder-scan novel with no url has no website`() {
        assertEquals(null, Sites.website(""))
        assertEquals(null, Sites.website("   "))
        assertEquals(null, Sites.website("not a url"))
    }
    /* ---- the busy-key (Sites.slugKey) ---- */

    /* The two halves of every "is this novel busy?" test: the service
       publishes slugKey(url), the guards ask with normKey(slug). They must
       agree per site, and for truyenfullmoi they did not — the novel URL
       ends "<slug>.<id>", the heuristic key carried the id, and every guard
       was dead for that site: Check status renamed files under a live
       download, and the delete flows would empty a folder the engine was
       writing into. */
    @Test
    fun `the busy key equals the normalized slug for every site`() {
        val urls = mapOf(
            "https://truyenfull.today/so-13-pho-mink/" to "so-13-pho-mink",
            "https://www.truyenfullmoi.com/so-13-pho-mink.1666/" to "so-13-pho-mink",
            "https://novelfull.com/the-kings-avatar.html" to "the-kings-avatar",
            "https://readnovel.me/novel3043-gunsoul.html" to "novel3043-gunsoul",
            "https://freewebnovel.com/novel/the-kings-avatar" to "the-kings-avatar",
            "https://vivutruyen2.net/nam-lan-mat-con/chuong-5/" to "nam-lan-mat-con",
        )
        for ((url, slug) in urls) {
            assertEquals(url, Ownership.normKey(slug), Sites.slugKey(url))
        }
    }

    /* a URL no site claims still yields a stable key — nothing can download
       from one, so no guard needs it, but it must not throw */
    @Test
    fun `an unclaimed url falls back to the path heuristic`() {
        assertEquals("somebook", Sites.slugKey("https://example.com/some-book.html"))
    }
}

/* The pattern that decides whether a file in the folder is a chapter at all.
   A name it doesn't match is invisible to the reader, the dedupe and the
   surplus sweep — which is deliberate for some names and a bug for others. */
class ChapterNameTest {

    private val re = ChapterName.RE

    @Test
    fun `ordinary chapter names match`() {
        assertTrue(re.matches("Chapter 1.txt"))
        assertTrue(re.matches("Chapter 4120.txt"))
    }

    @Test
    fun `merged and legacy titled names match`() {
        assertTrue(re.matches("Chapter 70-71.txt"))
        assertTrue(re.matches("Chapter 70 - Some Title.txt"))
    }

    /* the rename pass parks a chapter the site dropped under this name, and
       it has to stay visible in the reader */
    @Test
    fun `an evicted unlisted chapter is still a chapter`() {
        assertTrue(re.matches("Chapter 70 (unlisted).txt"))
    }

    /* half-written files must be invisible: the whole point of the .part name
       is that nothing adopts it as a finished chapter. SAF rewrites the
       extension to match the mime type, so both forms have to stay unmatched. */
    @Test
    fun `half written files are not chapters`() {
        assertFalse(re.matches("Chapter 5.txt.gz.part"))
        assertFalse(re.matches("Chapter 5.txt.gz.part.gz"))
    }

    /* Both shapes have to be recognised: we ask SAF for "<name>.part", and a
       provider that forces the extension to match the mime type creates
       "<name>.part.gz" instead. Missing either leaks half-written files. */
    @Test
    fun `both half written shapes are recognised`() {
        assertTrue(Zips.isPartName("Chapter 5.txt.gz.part"))
        assertTrue(Zips.isPartName("Chapter 5.txt.gz.part.gz"))
    }

    /* The sweep DELETES whatever this matches, from any folder under the
       user's tree — which may be a shared folder holding their own files.
       Matching ".part" anywhere destroyed them silently and unrecoverably. */
    @Test
    fun `a users own file is never mistaken for a half written chapter`() {
        assertFalse(Zips.isPartName("Chapter 12.part2.txt"))
        assertFalse(Zips.isPartName("notes.partial.txt"))
        assertFalse(Zips.isPartName("my.particulars.doc"))
        assertFalse(Zips.isPartName("Chapter 5.txt"))
        assertFalse(Zips.isPartName("Chapter 5.txt.gz"))
        /* ".part" IS the common convention for a partial download, so
           anchoring the match at the end was not enough on its own: every one
           of these ends in it, and the sweep visits every folder under the
           tree. What makes a file ours is the chapter name UNDER the mark. */
        assertFalse("the file the sweep must never touch", Zips.isPartName("movie.mp4.part"))
        assertFalse(Zips.isPartName("ubuntu.iso.part"))
        assertFalse(Zips.isPartName("archive.tar.part.gz"))
        assertFalse("not ours just because it starts the same way", Zips.isPartName("part~notes.txt"))
    }

    /* An UNCOMPRESSED chapter can't carry the mark as a suffix: SAF forces
       the extension to match the mime type, so "Chapter 5.txt.part" written
       as text/plain lands as "Chapter 5.txt.part.txt" — which this pattern
       matches, so a half-written file would read as a finished chapter, be
       indexed, and never be fetched again. */
    @Test
    fun `a half written plain chapter is invisible to the chapter pattern`() {
        val tmp = Zips.partName("Chapter 5.txt")
        assertFalse("a temporary name must not read as a chapter", re.matches(tmp))
        assertFalse(re.matches("$tmp.txt"))
        assertTrue("...and the sweep must still recognise it", Zips.isPartName(tmp))
        assertTrue(Zips.isPartName("$tmp.txt"))
    }

    /* SAF answers a taken name by MINTING one rather than failing, and a
       minted file matches nothing in the app: the reader can't see it, the
       sweeps ignore it, and the index records it as the chapter. The write
       has to notice. */
    @Test
    fun `a minted name is recognised as a collision`() {
        assertTrue(Zips.isMinted("Chapter 5.txt.gz", "Chapter 5.txt (1).gz"))
        assertTrue(Zips.isMinted("Chapter 5.txt", "Chapter 5 (2).txt"))
    }

    /* ...but SAF rewrites display names for other reasons too — it forces the
       extension to match the mime type, which this app relies on elsewhere.
       Treating every rewrite as a collision would delete the file just
       written and fail EVERY chapter on such a provider. */
    @Test
    fun `a provider normalising the name is not a collision`() {
        assertFalse(Zips.isMinted("Chapter 5.txt.gz", "Chapter 5.txt.gz"))
        assertFalse("an added extension is not a mint", Zips.isMinted("Chapter 5.txt", "Chapter 5.txt.txt"))
        assertFalse(Zips.isMinted("Chapter 5.txt.gz.part", "Chapter 5.txt.gz.part.gz"))
        assertFalse("another chapter is not our name minted", Zips.isMinted("Chapter 5.txt", "Chapter 6.txt"))
        assertFalse(Zips.isMinted("Chapter 5.txt", "Chapter 50 (1).txt"))
    }

    @Test
    fun `the finished name is unchanged by the temporary one`() {
        assertTrue(re.matches("Chapter 5.txt"))
        assertFalse(Zips.isPartName("Chapter 5.txt"))
    }

    @Test
    fun `a compressed chapter is not matched under its raw name`() {
        assertFalse(re.matches("Chapter 5.txt.gz"))
        assertTrue(Zips.isGzName("Chapter 5.txt.gz"))
        assertTrue(re.matches("Chapter 5.txt.gz".removeSuffix(".gz")))
    }

    @Test
    fun `unrelated files are not chapters`() {
        assertFalse(re.matches("cover.jpg"))
        assertFalse(re.matches("notes.txt"))
    }

    @Test
    fun `a title suffix is the same chapter, an unlisted or merged neighbour is not`() {
        assertTrue(ChapterName.same("Chapter 70.txt", "Chapter 70 - Title.txt"))
        assertFalse(ChapterName.same("Chapter 70.txt", "Chapter 70 (unlisted).txt"))
        assertFalse(ChapterName.same("Chapter 70.txt", "Chapter 70-71.txt"))
        assertFalse(ChapterName.same("Chapter 70.txt", "Chapter 71.txt"))
    }

}
