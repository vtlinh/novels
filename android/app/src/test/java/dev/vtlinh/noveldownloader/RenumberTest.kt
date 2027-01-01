package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/* Which file becomes which chapter when the site's listing shifts.

   "Chapter N.txt" means the Nth entry in the site's listing, so inserting or
   removing a chapter renames everything after it. Getting this wrong doesn't
   fail loudly — it silently serves one chapter's text under another's name,
   and the recorded page travels with the move, so the mistake becomes the
   new truth. Every case here is one that shipped. */
class RenumberTest {

    private fun slots(vararg pairs: Pair<String, String>) =
        pairs.map { (url, want) -> Renumber.Slot(url, want) }

    /* nothing changed: no moves, and no needless work */
    @Test
    fun `a listing that matches the disk plans nothing`() {
        val plan = Renumber.plan(
            slots("u1" to "Chapter 1.txt", "u2" to "Chapter 2.txt"),
            byUrl = mapOf("u1" to "Chapter 1.txt", "u2" to "Chapter 2.txt"),
        )
        assertTrue(plan.pending.isEmpty())
        assertTrue(plan.linkNow.isEmpty())
    }

    /* the site inserts a chapter at the front: everything shifts up one, and
       the walk must be last-chapter-first so each target is free in turn */
    @Test
    fun `an inserted chapter shifts everything after it up`() {
        val plan = Renumber.plan(
            slots("new" to "Chapter 1.txt", "u1" to "Chapter 2.txt", "u2" to "Chapter 3.txt"),
            byUrl = mapOf("u1" to "Chapter 1.txt", "u2" to "Chapter 2.txt"),
        )
        assertEquals("Chapter 3.txt", plan.pending["Chapter 2.txt"])
        assertEquals("Chapter 2.txt", plan.pending["Chapter 1.txt"])
        /* highest first, so each move frees the slot the next one needs */
        assertEquals(listOf("Chapter 2.txt", "Chapter 1.txt"), plan.pending.keys.toList())
    }

    /* the site drops a chapter: everything after it shifts down */
    @Test
    fun `a removed chapter shifts everything after it down`() {
        val plan = Renumber.plan(
            slots("u1" to "Chapter 1.txt", "u3" to "Chapter 2.txt"),
            byUrl = mapOf("u1" to "Chapter 1.txt", "u2" to "Chapter 2.txt", "u3" to "Chapter 3.txt"),
        )
        assertEquals("Chapter 2.txt", plan.pending["Chapter 3.txt"])
        /* the dropped chapter's own file is not moved by this pass — it is no
           longer listed, so it is the dedupe's business, not the renamer's */
        assertNull(plan.pending["Chapter 2.txt"])
    }

    /* a recorded page is proof, and a heading is only asked for without one */
    @Test
    fun `a recorded page goes before a heading`() {
        val plan = Renumber.plan(
            slots("uA" to "Chapter 39.txt"),
            byUrl = mapOf("uA" to "Chapter 39.txt"),
            recognised = mapOf("uA" to "Chapter 12.txt"),
        )
        assertTrue(plan.pending.isEmpty())
        assertTrue(plan.linkNow.isEmpty())
    }

    @Test
    fun `a recognised file moves to its place and gets its page`() {
        val plan = Renumber.plan(
            slots("uB" to "Chapter 40.txt"), byUrl = emptyMap(), recognised = mapOf("uB" to "Chapter 39-2.txt"),
        )
        assertEquals("Chapter 40.txt", plan.pending["Chapter 39-2.txt"])
        assertEquals("uB", plan.claimedUrl["Chapter 39-2.txt"])
    }

    @Test
    fun `a file already in place gets its page recorded without moving`() {
        val plan = Renumber.plan(
            slots("uB" to "Chapter 39.txt"), byUrl = emptyMap(), recognised = mapOf("uB" to "Chapter 39.txt"),
        )
        assertTrue(plan.pending.isEmpty())
        assertEquals(listOf("Chapter 39.txt" to "uB"), plan.linkNow)
    }

    /* ---- byHeading: which chapter a file with no page on record holds ---- */

    private fun listed(vararg chapters: Pair<Int, String>) = chapters.mapIndexed { i, (num, text) ->
        Renumber.Listed("u${i + 1}", ChapterName.at(i), num, text)
    }

    /* The whole-library shift: a listing that opens with an unnumbered extra
       runs one ahead of the site's numbers. Matching by number took every
       file for its neighbour, and recorded it. */
    @Test
    fun `a book whose numbers run behind its positions is not shifted`() {
        val list = listed(1 to "Characters", 1 to "Chapter 1: Dawn", 2 to "Chapter 2: Noon", 3 to "Chapter 3: Dusk")
        val files = mapOf(
            "Chapter 1.txt" to "Chapter 1: Characters", "Chapter 2.txt" to "Chapter 1: Dawn",
            "Chapter 3.txt" to "Chapter 2: Noon", "Chapter 4.txt" to "Chapter 3: Dusk",
        )
        assertEquals(
            (1..4).associate { "u$it" to "Chapter $it.txt" },
            Renumber.byHeading(list, files),
        )
    }

    @Test
    fun `a file named the old way is found by its title`() {
        val list = listed(70 to "Chương 70: Mở", 70 to "Chương 70: Kết", 71 to "Chương 71: Sau")
        val files = mapOf(
            "Chapter 70.txt" to "Chapter 70: Mở", "Chapter 70-2.txt" to "Chapter 70: Kết",
            "Chapter 71 - Sau.txt" to "Chapter 0: Sau",
        )
        assertEquals(
            mapOf("u1" to "Chapter 70.txt", "u2" to "Chapter 70-2.txt", "u3" to "Chapter 71 - Sau.txt"),
            Renumber.byHeading(list, files),
        )
    }

    @Test
    fun `a title many chapters share says nothing by itself`() {
        val list = listed(1 to "Chapter 1: Interlude", 2 to "Chapter 2: Interlude", 3 to "Chapter 3: End")
        /* in place and with the right number: that chapter. Elsewhere: unknown. */
        assertEquals(mapOf("u2" to "Chapter 2.txt"), Renumber.byHeading(list, mapOf("Chapter 2.txt" to "Chapter 2: Interlude")))
        assertEquals(emptyMap<String, String>(), Renumber.byHeading(list, mapOf("Chapter 9.txt" to "Chapter 1: Interlude")))
    }

    @Test
    fun `a heading that contradicts the list is left alone`() {
        val list = listed(1 to "Chapter 1: Dawn", 2 to "Chapter 2: Noon")
        val files = mapOf("Chapter 1.txt" to "Chapter 1: Night", "Chapter 2.txt" to "Chapter 7: Noon")
        assertEquals(emptyMap<String, String>(), Renumber.byHeading(list, files))
    }

    @Test
    fun `a chapter with only a number is known by a number no other has`() {
        val list = listed(1 to "Notice", 1 to "Chương 1", 2 to "Chương 2")
        val files = mapOf("Chapter 1.txt" to "Chapter 1", "Chapter 2.txt" to "Chapter 2")
        assertEquals(mapOf("u3" to "Chapter 2.txt"), Renumber.byHeading(list, files))
    }

    /* Extras carry the number before them, so after a shift the file in one's
       place can be the next one, with the same number and the same title. */
    @Test
    fun `a run of extras is matched in order, or not at all`() {
        val list = listed(1 to "Notice", 1 to "Chapter 1: A", 1 to "Extra", 1 to "Extra", 2 to "Chapter 2: B")
        val files = mapOf(
            "Chapter 1.txt" to "Chapter 1: A", "Chapter 2.txt" to "Chapter 1: Extra",
            "Chapter 3.txt" to "Chapter 1: Extra", "Chapter 4.txt" to "Chapter 2: B",
        )
        val match = Renumber.byHeading(list, files)
        assertEquals((2..5).associate { "u$it" to "Chapter ${it - 1}.txt" }, match)
        assertEquals(
            mapOf("u2" to "Chapter 1.txt", "u5" to "Chapter 4.txt"),
            Renumber.byHeading(list, files - "Chapter 2.txt"),
        )
        /* headings that say 0 do not tell which extra is which */
        val unnumbered = files.mapValues { it.value.replace("1: Extra", "0: Extra") }
        assertEquals(setOf("u2", "u5"), Renumber.byHeading(list, unnumbered).keys)
    }

    /* I Shall Seal the Heavens on novelfull.com: its links carry no titles, the
       files do, and the interlude was added after they were saved. */
    @Test
    fun `a list without titles is matched by number`() {
        val list = listed(284 to "Chapter 284", 285 to "Chapter 285", 285 to "Interlude", 286 to "Chapter 286", 287 to "Chapter 287")
        val files = mapOf(
            "Chapter 286.txt" to "Chapter 286: The Most Powerful!", "Chapter 287.txt" to "Chapter 287: Blood Divinity",
        )
        assertEquals(mapOf("u4" to "Chapter 286.txt", "u5" to "Chapter 287.txt"), Renumber.byHeading(list, files))
        assertEquals(
            mapOf("u2" to "Chapter 285.txt"),
            Renumber.byHeading(list, mapOf("Chapter 285.txt" to "Chapter 285: The Lightning Cloud")),
        )
        /* a title of some other chapter's is believed over the number */
        assertEquals(
            mapOf("u5" to "Chapter 287.txt"),
            Renumber.byHeading(list, files + ("Chapter 286.txt" to "Chapter 286: Interlude")),
        )
    }

    @Test
    fun `a number alone is not believed where it may mean another chapter`() {
        /* the extra after a chapter whose title the site has changed */
        val extra = listed(5 to "Chapter 5: Foo", 5 to "Chapter 5")
        assertEquals(emptyMap<String, String>(), Renumber.byHeading(extra, mapOf("Chapter 5.txt" to "Chapter 5: Bar")))
        /* named by position and numbered two lower by an older rule */
        val list = listed(*(1..10).map { it to "Chapter $it" }.toTypedArray())
        val linked = (1..4).associate { "u$it" to "Chapter $it.txt" }
        for (title in listOf("", ": Some Title")) {
            val lower = (5..10).associate { "Chapter $it.txt" to "Chapter ${it - 2}$title" }
            val told = Renumber.byHeading(list, lower, linked)
            val unplaced = lower.keys - told.values.toSet()
            val wants = (1..10).associate { "u$it" to "Chapter $it.txt" }
            assertEquals(emptyMap<String, String>(), Renumber.withoutPushing(told, wants, unplaced))
        }
        /* the title gives another number than the heading */
        assertEquals(
            emptyMap<String, String>(),
            Renumber.byHeading(listed(2 to "Chapter 2", 3 to "Chapter 3"), mapOf("Chapter 3.txt" to "Chapter 3: Chapter 5: Some Title")),
        )
    }

    @Test
    fun `two numbers in a title stay apart`() {
        val list = listed(1 to "Chapter 1: Battle (1/2)", 2 to "Chapter 2: Battle 12")
        assertEquals(mapOf("u2" to "Chapter 2.txt"), Renumber.byHeading(list, mapOf("Chapter 2.txt" to "Chapter 2: Battle 12")))
    }

    @Test
    fun `quotes and dashes do not make another title`() {
        val list = listed(7 to "Chapter 7 - Grotto-Heaven's Calamity")
        assertEquals(mapOf("u1" to "Chapter 9.txt"), Renumber.byHeading(list, mapOf("Chapter 9.txt" to "Chapter 7: Grotto–Heaven’s  Calamity")))
    }

    /* Cultivation Chat Group there: the last number in the address, two lower,
       was once taken for the chapter's. */
    @Test
    fun `a number the title gives counts as well`() {
        val list = listed(
            2962 to "Chapter 2962 - Chapter 2962: Chapter 2960: Teaming Up",
            2963 to "Chapter 2963 - Chapter 2963: Chapter 2961: Not Very Smart",
        )
        val files = mapOf(
            "Chapter 2960-2.txt" to "Chapter 2960: Chapter 2962: Chapter 2960: Teaming Up",
            "Chapter 2.txt" to "Chapter 2961: Chapter 2963: Chapter 2961: Not Very Smart",
        )
        assertEquals(mapOf("u1" to "Chapter 2960-2.txt", "u2" to "Chapter 2.txt"), Renumber.byHeading(list, files))
    }

    @Test
    fun `a new title is believed once nearly every other file is in place`() {
        val list = listed(*(1..10).map { it to "Chapter $it: T$it" }.toTypedArray())
        val files = mapOf("Chapter 10.txt" to "Chapter 10: Contrac")
        assertEquals(emptyMap<String, String>(), Renumber.byHeading(list, files, (1..2).associate { "u$it" to "Chapter $it.txt" }))
        assertEquals(mapOf("u10" to "Chapter 10.txt"), Renumber.byHeading(list, files, (1..9).associate { "u$it" to "Chapter $it.txt" }))
        assertEquals(
            emptyMap<String, String>(),
            Renumber.byHeading(list, mapOf("Chapter 10.txt" to "Chapter 9: Contrac"), (1..9).associate { "u$it" to "Chapter $it.txt" }),
        )
    }

    @Test
    fun `what was left out is counted by its reason`() {
        val list = listed(1 to "Chapter 1: A", 2 to "Chapter 2: Extra", 3 to "Chapter 3: Extra", 4 to "Chapter 4: D", 5 to "Chapter 5: E")
        val files = mapOf(
            "Chapter 1.txt" to "Chapter 1: A", "Chapter 8.txt" to "Chapter 2: Extra",
            "Chapter 9.txt" to "Chapter 7: D", "Chapter 10.txt" to "Chapter 9", "Chapter 11.txt" to "Chapter 5: Gone",
        )
        val matched = Renumber.byHeading(list, files)
        assertEquals(mapOf("u1" to "Chapter 1.txt"), matched)
        assertEquals(
            mapOf("titleShared" to 1, "numberDiffers" to 1, "untitled" to 1, "titleNotListed" to 1),
            Renumber.whyUnmatched(list, files, matched.values),
        )
    }

    @Test
    fun `a chapter nobody could name is not pushed out of its place`() {
        val wants = (1..5).associate { "u$it" to "Chapter $it.txt" }
        val found = mapOf("u1" to "Chapter 1.txt", "u3" to "Chapter 2.txt", "u4" to "Chapter 3.txt", "u2" to "Chapter 9.txt")
        assertEquals(found, Renumber.withoutPushing(found, wants, emptySet()))
        /* 3 -> 4 would push out the unknown 4, so 2 -> 3 and 9 -> 2 wait too */
        assertEquals(mapOf("u1" to "Chapter 1.txt"), Renumber.withoutPushing(found, wants, setOf("Chapter 4.txt")))
    }

    /* A plan must never send two files to the same name — that is how one
       chapter's text ends up written over another's. */
    @Test
    fun `no two files are ever planned onto the same name`() {
        val n = 200
        val order = (1..n).map { Renumber.Slot("u$it", "Chapter ${it + 1}.txt") }
        val byUrl = (1..n).associate { "u$it" to "Chapter $it.txt" }
        val plan = Renumber.plan(order, byUrl)
        val targets = plan.pending.values
        assertEquals("every move must have a distinct target", targets.size, targets.toSet().size)
    }

    /* Applying a plan and re-planning must produce nothing: a pass that keeps
       finding work is a pass that walks the library a little further out of
       place on every run. */
    @Test
    fun `re-planning after applying a plan is a no-op`() {
        val n = 50
        val order = (1..n).map { Renumber.Slot("u$it", "Chapter ${it + 1}.txt") }
        val before = (1..n).associate { "u$it" to "Chapter $it.txt" }
        val plan = Renumber.plan(order, before)

        // apply it: every from -> to move, highest first
        val after = before.toMutableMap()
        for ((from, to) in plan.pending) {
            val url = after.entries.first { it.value == from }.key
            after[url] = to
        }
        val again = Renumber.plan(order, after)
        assertTrue("a settled library must plan no further moves", again.pending.isEmpty())
    }

    /* the whole point of the reversed walk: a shift up must not plan a move
       into a slot that is still occupied by a file moving later */
    @Test
    fun `a shift up is ordered so each target is freed before it is needed`() {
        val n = 20
        val order = (1..n).map { Renumber.Slot("u$it", "Chapter ${it + 1}.txt") }
        val byUrl = (1..n).associate { "u$it" to "Chapter $it.txt" }
        val plan = Renumber.plan(order, byUrl)

        val occupied = byUrl.values.toMutableSet()
        for ((from, to) in plan.pending) {
            assertFalse("$to must be free when $from moves into it", to in occupied)
            occupied.remove(from)
            occupied.add(to)
        }
    }

    /* ---- the heading number (Renumber.headingNumbers) ---- */

    /* readnovel names chapters after their titles — no chapter-N in the URL,
       nothing parseable in the link text — so EVERY entry arrives unnumbered.
       The engine used to substitute a literal 0, and every file in the book
       opened "Chapter 0: …". Position is the site's real answer. */
    @Test
    fun `a fully unnumbered listing takes positions, not zeros`() {
        assertEquals(listOf(1, 2, 3, 4), Renumber.headingNumbers(listOf(null, null, null, null)))
    }

    /* a prologue ahead of chapter 1: the leading entry has no number before
       it to inherit, so it takes its position rather than 0 */
    @Test
    fun `a leading unnumbered entry takes its position`() {
        assertEquals(listOf(1, 1, 2), Renumber.headingNumbers(listOf(null, 1, 2)))
    }

    /* an interlude between numbered chapters keeps the number before it —
       that is where the page puts it, and the behaviour that already shipped */
    @Test
    fun `an unnumbered entry after a numbered one keeps the prior number`() {
        assertEquals(listOf(40, 40, 41), Renumber.headingNumbers(listOf(40, null, 41)))
    }

    @Test
    fun `numbered entries keep the site's own numbers`() {
        assertEquals(listOf(7, 9, 12), Renumber.headingNumbers(listOf(7, 9, 12)))
    }

    /* After a folder move the re-listing leaves a deleted chapter's row with
       a blank URI. Counted as on disk, that chapter was never fetched again. */
    @Test
    fun `a row with no location is not a file on disk`() {
        assertEquals(
            setOf("Chapter 1.txt"),
            Renumber.locatedNames(
                mapOf("Chapter 1.txt" to "content://doc/1", "Chapter 2.txt" to ""),
            ),
        )
    }

    /* The site gave the reader's chapter a new address: the rename moves the
       old file aside, the download brings the chapter back under its listed
       name, and the old copy goes as a duplicate. */
    @Test
    fun `the reading place follows a chapter through being moved aside and replaced`() {
        val listed = "Chapter 12.txt"
        val aside = Renumber.asideName(listed) { false }
        val start = mapOf<String, Any?>(
            "lastCh:library-of-heaven-s-path" to listed,
            "ttsPos:library-of-heavens-path" to "$listed|7",
            "sleepTo:library-of-heavens-path" to listed,
            "lastCh:another-novel" to listed,
            "lastChAt:library-of-heavens-path" to 5L,
        )
        val slug = "library-of-heavens-path"
        val moved = start + Renumber.movedSpots(start, slug, mapOf(listed to aside))
        assertEquals("$aside|7", moved["ttsPos:$slug"])
        assertEquals(aside, moved["sleepTo:$slug"])
        assertEquals(start, moved + Renumber.movedSpots(moved, slug, mapOf(aside to listed)))
        assertEquals(listed, moved["lastCh:another-novel"])
    }

    @Test
    fun `a spot in a chapter that did not move is left alone`() {
        val prefs = mapOf("lastCh:a" to "Chapter 3.txt", "ttsPos:a" to "Chapter 3.txt")
        assertEquals(emptyMap<String, String>(), Renumber.movedSpots(prefs, "a", mapOf("Chapter 4.txt" to "Chapter 5.txt")))
    }

    @Test
    fun `a file moved aside never takes a name in use`() {
        val taken = setOf("Chapter 5 (unlisted).txt", "Chapter 5 (unlisted 2).txt")
        assertEquals("Chapter 5 (unlisted 3).txt", Renumber.asideName("Chapter 5.txt", taken::contains))
    }
}
