package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/* Auto-generate picks chapters N ≥ from where (N − from) is a
   multiple of every, at most one per the wait in Settings. The next due
   N that is not downloaded yet waits — a later due chapter is
   not used in its place. A posted chapter shows Poll image instead
   of Generate. */
class ChapterImagesTest {

    /* Linh's task makes the pictures missing from posts up to 30 days old. */
    @Test
    fun `a post is overdue only past the 30 days and a margin`() {
        val day = 24L * 60L * 60L * 1000L
        assertFalse(ChapterImages.overdue(0L, 30L * day))
        assertFalse(ChapterImages.overdue(0L, 31L * day - 1))
        assertTrue(ChapterImages.overdue(0L, 31L * day))
    }

    @Test
    fun `a chapter counts as posted when it last was, by the app or as Slack has it`() {
        assertEquals(null, ChapterImages.lastPosted(null, emptyList()))
        assertEquals(5_000L, ChapterImages.lastPosted(5_000L, listOf("")))
        assertEquals(1_700_000_000_000L, ChapterImages.lastPosted(5_000L, listOf("1700000000.000200", "1600000000.1")))
        assertEquals(1_800_000_000_000L, ChapterImages.lastPosted(1_800_000_000_000L, listOf("1700000000.000200")))
    }

    private fun look(
        png: ByteArray? = null,
        threads: List<String> = listOf("1.1"),
        gone: Boolean = false,
        onDisk: Boolean = false,
        askedAt: Long? = 1_000_000L,
        after: Long = 60_000L,
        complete: Boolean = true,
    ) = ChapterImages.lookOf(
        SlackPoster.Existing(png, threads, threadsGone = gone, complete = complete), onDisk, askedAt, 1_000_000L + after,
    )

    /* One miss used to end the wait: a picture Slack finished later was
       only fetched when the reader tapped Poll image. */
    @Test
    fun `a posted chapter with no picture yet is looked for again until it is overdue`() {
        assertEquals(ChapterImages.Look.WAITING, look())
        assertEquals(ChapterImages.Look.WAITING, look(after = ChapterImages.ASK_AGAIN_MS - 1))
        assertEquals(ChapterImages.Look.OVERDUE, look(after = ChapterImages.ASK_AGAIN_MS))
        /* posted, but Slack never said in which thread */
        assertEquals(ChapterImages.Look.WAITING, look(threads = emptyList()))
    }

    @Test
    fun `a chapter is posted only when Slack has no post of it that can still get a picture`() {
        val mayPost = ChapterImages.Look.values().filter { it.mayPost }
        assertEquals(listOf(ChapterImages.Look.GONE, ChapterImages.Look.NOT_POSTED, ChapterImages.Look.OVERDUE), mayPost)
        assertEquals(ChapterImages.Look.NOT_POSTED, look(threads = emptyList(), askedAt = null))
        assertEquals(ChapterImages.Look.OVERDUE, look(threads = emptyList(), after = ChapterImages.ASK_AGAIN_MS))
        /* found in the channel with no record here: dated by its thread */
        assertEquals(ChapterImages.Look.WAITING, look(threads = listOf("1000.1"), askedAt = null))
        assertEquals(
            ChapterImages.Look.OVERDUE,
            look(threads = listOf("1000.1"), askedAt = null, after = ChapterImages.ASK_AGAIN_MS),
        )
        /* posted again since, by another phone */
        assertEquals(
            ChapterImages.Look.WAITING,
            look(threads = listOf("1000.1", "1002.1"), after = ChapterImages.ASK_AGAIN_MS),
        )
    }

    @Test
    fun `a post whose thread was only half read waits a week longer`() {
        val end = ChapterImages.ASK_AGAIN_MS + ChapterImages.HALF_READ_MS
        assertEquals(ChapterImages.Look.WAITING, look(after = end - 1, complete = false))
        assertEquals(ChapterImages.Look.OVERDUE, look(after = end, complete = false))
    }

    @Test
    fun `each overdue post allows one more automatic try`() {
        val first = ChapterImages.autoTriedKey("sky", "Chapter 1.txt")
        assertEquals("imgAuto:sky:Chapter 1.txt", first)
        assertEquals(3, setOf(first, ChapterImages.autoTriedKey("sky", "Chapter 1.txt", 5L), ChapterImages.autoTriedKey("sky", "Chapter 1.txt", 6L)).size)
    }

    @Test
    fun `a deleted Slack post stops the wait before 30 days are up`() {
        assertEquals(ChapterImages.Look.GONE, look(gone = true))
        assertEquals(ChapterImages.Look.GONE, look(gone = true, after = 2 * ChapterImages.ASK_AGAIN_MS))
    }

    @Test
    fun `a picture found or already here needs nothing more`() {
        assertEquals(ChapterImages.Look.SAVED, look(png = ByteArray(1)))
        assertEquals(ChapterImages.Look.SAVED, look(png = ByteArray(1), after = 2 * ChapterImages.ASK_AGAIN_MS))
        assertEquals(ChapterImages.Look.SAVED, look(onDisk = true, threads = emptyList(), askedAt = null))
    }

    @Test
    fun `auto-generate waits 30 minutes between chapters`() {
        val start = 1_000_000L
        assertEquals("autoImageGapMinutes", ChapterImages.GLOBAL_GAP_MINUTES_KEY)
        assertEquals(30, ChapterImages.AUTO_GAP_MINUTES_DEFAULT)
        assertEquals(30L * 60L * 1000L, ChapterImages.AUTO_GAP_MS)
        assertEquals(ChapterImages.AUTO_GAP_MS, ChapterImages.gapMs(30))
        assertTrue(ChapterImages.autoReady(0L, start))
        assertFalse(ChapterImages.autoReady(start, start))
        assertFalse(ChapterImages.autoReady(start, start + ChapterImages.AUTO_GAP_MS - 1))
        assertTrue(ChapterImages.autoReady(start, start + ChapterImages.AUTO_GAP_MS))
        assertEquals(0L, ChapterImages.autoWaitMs(0L, start))
        assertEquals(ChapterImages.AUTO_GAP_MS, ChapterImages.autoWaitMs(start, start))
        assertEquals(0L, ChapterImages.autoWaitMs(start, start + ChapterImages.AUTO_GAP_MS))
        assertEquals(
            ChapterImages.AUTO_GAP_MS,
            ChapterImages.backgroundWaitMs(true, posted = true, lastAt = start, now = start),
        )
        assertEquals(
            0L,
            ChapterImages.backgroundWaitMs(false, posted = false, lastAt = start, now = start),
        )
        assertEquals(
            ChapterImages.AUTO_GAP_MS,
            ChapterImages.backgroundWaitMs(true, posted = false, lastAt = start, now = start),
        )
        assertEquals(
            ChapterImages.AUTO_GAP_MS,
            ChapterImages.backgroundWaitMs(
                true, posted = false, lastAt = start,
                now = start + ChapterImages.AUTO_GAP_MS,
            ),
        )
    }

    @Test
    fun `auto-generate wait minutes can be shorter or longer than the default`() {
        val start = 1_000_000L
        val five = ChapterImages.gapMs(5)
        assertEquals(5L * 60L * 1000L, five)
        assertFalse(ChapterImages.autoReady(start, start + five - 1, five))
        assertTrue(ChapterImages.autoReady(start, start + five, five))
        assertEquals(five, ChapterImages.autoWaitMs(start, start, five))
        assertEquals(
            five,
            ChapterImages.backgroundWaitMs(
                true, posted = true, lastAt = start, now = start, gapMs = five,
            ),
        )
        assertEquals(1, ChapterImages.clampGapMinutes(0))
        assertEquals(1, ChapterImages.clampGapMinutes(-3))
        assertEquals(24 * 60, ChapterImages.clampGapMinutes(10_000))
        assertEquals(ChapterImages.gapMs(1), ChapterImages.gapMs(0))
    }

    @Test
    fun `auto-generate prefers the novel read most recently`() {
        val older = "older" to 10L
        val newer = "newer" to 50L
        val unread = "unread" to 0L
        assertEquals(
            listOf("newer", "older", "unread"),
            ChapterImages.byLastRead(
                listOf(unread, older, newer),
                { it.second },
                { it.first },
            ).map { it.first },
        )
    }

    @Test
    fun `the novel open in the reader is the one being read`() {
        val reads = mapOf("older" to 10L, "newer" to 50L, "never" to 0L)
        assertEquals("open", ChapterImages.currentSlug("open", mapOf("open" to 0L, "newer" to 50L)))
        assertEquals("newer", ChapterImages.currentSlug(null, reads))
        assertEquals("newer", ChapterImages.currentSlug("", reads))
        assertEquals("newer", ChapterImages.currentSlug("gone", reads))
        assertEquals("a", ChapterImages.currentSlug(null, mapOf("b" to 5L, "a" to 5L)))
        assertEquals("only", ChapterImages.currentSlug(null, mapOf("only" to 1L)))
        assertNull(ChapterImages.currentSlug(null, mapOf("never" to 0L)))
        assertNull(ChapterImages.currentSlug(null, emptyMap()))
        assertEquals("open", ChapterImages.currentSlug("open", emptyMap()))
    }

    @Test
    fun `a document open in the reader is not the novel being read`() {
        assertNull(ChapterImages.openedSlug(null))
        assertNull(ChapterImages.openedSlug(""))
        assertNull(ChapterImages.openedSlug("not json"))
        assertEquals(
            "my-book",
            ChapterImages.openedSlug("""{"dir":"d","title":"The Book","slug":"my-book"}"""),
        )
        assertEquals(
            "my-book",
            ChapterImages.openedSlug("""{"slug" : "my-book"}"""),
        )
        assertNull(
            ChapterImages.openedSlug("""{"slug":"my-book","document":true}"""),
        )
        assertNull(
            ChapterImages.openedSlug("""{"slug":"my-book","document" : true}"""),
        )
        assertEquals(
            "real-one",
            ChapterImages.openedSlug(
                """{"title":"He said \"slug\": \"oops\"","slug":"real-one"}""",
            ),
        )
        assertEquals(
            "real",
            ChapterImages.openedSlug(
                """{"title":"not \"document\": true","slug":"real"}""",
            ),
        )
        assertNull(ChapterImages.openedSlug("""{"slug":""}"""))
    }

    @Test
    fun `the novel being read is asked for a picture first`() {
        assertEquals(
            listOf("open", "newer", "older"),
            ChapterImages.pinFirst(listOf("newer", "older", "open"), "open") { it },
        )
        assertEquals(
            listOf("newer", "older"),
            ChapterImages.pinFirst(listOf("newer", "older"), "newer") { it },
        )
        assertEquals(
            listOf("newer", "older"),
            ChapterImages.pinFirst(listOf("newer", "older"), null) { it },
        )
        assertEquals(
            listOf("newer"),
            ChapterImages.pinFirst(listOf("newer"), "other") { it },
        )
        assertEquals(
            listOf("a", "b"),
            ChapterImages.pinFirst(listOf("a", "b"), "missing") { it },
        )
    }

    @Test
    fun `auto-generate waits when the starting chapter is not downloaded yet`() {
        val laterOnly = listOf("Chapter 21.txt", "Chapter 41.txt")
        assertEquals(null, ChapterImages.nextDueName(laterOnly, 1, 20) { false })
        val notYet = listOf("Chapter 1.txt", "Chapter 80.txt", "Chapter 120.txt")
        assertEquals(null, ChapterImages.nextDueName(notYet, 100, 20) { false })
        val ready = listOf("Chapter 80.txt", "Chapter 100.txt", "Chapter 120.txt")
        assertEquals("Chapter 100.txt", ChapterImages.nextDueName(ready, 100, 20) { false })
        val firstDone = listOf("Chapter 1.txt", "Chapter 21.txt")
        assertEquals(
            "Chapter 21.txt",
            ChapterImages.nextDueName(firstDone, 1, 20) { it == "Chapter 1.txt" },
        )
    }

    @Test
    fun `auto-generate picks nothing when every due chapter is already done`() {
        val chapters = listOf("Chapter 1.txt", "Chapter 2.txt", "Chapter 21.txt")
        assertEquals(
            null,
            ChapterImages.nextDueName(chapters, 1, 20) {
                it == "Chapter 1.txt" || it == "Chapter 21.txt"
            },
        )
        assertEquals(
            null,
            ChapterImages.nextDueName(listOf("Chapter 2.txt", "notes.txt"), 1, 20) { false },
        )
    }

    @Test
    fun `a finished novel always gets its last 5 chapters`() {
        assertEquals(0, ChapterImages.lastCount(false))
        assertEquals(5, ChapterImages.lastCount(true))
        val chapters = (1..48).map { "Chapter $it.txt" } + "notes.txt"
        assertEquals(
            (44..48).map { "Chapter $it.txt" },
            ChapterImages.lastChapters(chapters.shuffled(java.util.Random(7)), 5),
        )
        assertEquals(emptyList<String>(), ChapterImages.lastChapters(chapters, 0))
        assertEquals(
            listOf("Chapter 1.txt", "Chapter 2.txt"),
            ChapterImages.lastChapters(listOf("Chapter 2.txt", "Chapter 1.txt"), 5),
        )
        assertEquals(
            listOf("Chapter 1.txt", "Chapter 21.txt", "Chapter 41.txt"),
            ChapterImages.dueChapters(chapters, 1, 20),
        )
        assertEquals(
            listOf("Chapter 1.txt", "Chapter 21.txt", "Chapter 41.txt") +
                (44..48).map { "Chapter $it.txt" },
            ChapterImages.dueChapters(chapters, 1, 20, 5),
        )
        val done = setOf("Chapter 1.txt", "Chapter 21.txt", "Chapter 41.txt")
        assertEquals(null, ChapterImages.nextDueName(chapters, 1, 20) { it in done })
        assertEquals(
            "Chapter 44.txt",
            ChapterImages.nextDueName(chapters, 1, 20, 5) { it in done },
        )
        assertEquals(
            "Chapter 1.txt",
            ChapterImages.nextDueName(chapters, 1, 20, 5) { false },
        )
        assertEquals(
            "Chapter 46.txt",
            ChapterImages.nextDueName(chapters, 1, 20, 5) {
                it in done || it == "Chapter 44.txt" || it == "Chapter 45.txt"
            },
        )
        assertEquals(
            null,
            ChapterImages.nextDueName(chapters, 1, 20, 5) {
                it in done || ChapterImages.lastChapters(chapters, 5).contains(it)
            },
        )
        assertEquals(
            "Chapter 44.txt",
            ChapterImages.nextDueName(chapters, 100, 20, 5) { false },
        )
    }

    @Test
    fun `a gap in a finished novel's numbering does not hold back its ending`() {
        val chapters = (1..30).filter { it != 21 }.map { "Chapter $it.txt" }
        assertEquals(
            null,
            ChapterImages.nextDueName(chapters, 1, 20) { it == "Chapter 1.txt" },
        )
        assertEquals(
            "Chapter 26.txt",
            ChapterImages.nextDueName(chapters, 1, 20, 5) { it == "Chapter 1.txt" },
        )
    }

    @Test
    fun `waiting downloads use the same last-read order`() {
        data class Wait(val slug: String, val chapter: String, val lastRead: Long)
        val waits = listOf(
            Wait("old", "Chapter 1.txt", 10),
            Wait("new", "Chapter 40.txt", 80),
            Wait("mid", "Chapter 2.txt", 40),
            Wait("never", "Chapter 3.txt", 0),
        )
        assertEquals(
            listOf("new", "mid", "old", "never"),
            ChapterImages.byLastRead(waits, { it.lastRead }, { it.slug }).map { it.slug },
        )
    }

    @Test
    fun `auto-generate prefs are keyed by novel slug`() {
        assertEquals("autoImage:than-y", ChapterImages.autoEnabledKey("than-y"))
        assertEquals("autoImageEvery:than-y", ChapterImages.autoEveryKey("than-y"))
        assertEquals("autoImageFrom:than-y", ChapterImages.autoFromKey("than-y"))
        assertEquals("novelRead:than-y", ChapterImages.readKey("than-y"))
        assertEquals("autoImageReadingOnly", ChapterImages.GLOBAL_READING_KEY)
        assertEquals("lastReading", ChapterImages.LAST_READING_KEY)
        assertNotEquals(ChapterImages.autoEnabledKey("a"), ChapterImages.autoEnabledKey("b"))
        assertNotEquals(ChapterImages.autoEveryKey("a"), ChapterImages.autoEveryKey("b"))
        assertNotEquals(ChapterImages.autoFromKey("a"), ChapterImages.autoFromKey("b"))
    }

    @Test
    fun `a novel switch on overrides the global filters`() {
        assertTrue(
            ChapterImages.autoApplies(
                novelOn = true, globalOn = false,
                stars = 0, minStars = 7,
                read = false,
            ),
        )
        assertFalse(
            ChapterImages.autoApplies(
                novelOn = false, globalOn = false,
                stars = 10, minStars = 7,
                read = false,
            ),
        )
        assertTrue(
            ChapterImages.autoApplies(
                novelOn = false, globalOn = true,
                stars = 8, minStars = 7,
                read = false,
            ),
        )
        assertFalse(
            ChapterImages.autoApplies(
                novelOn = false, globalOn = true,
                stars = 6, minStars = 7,
                read = false,
            ),
        )
        assertFalse(
            ChapterImages.autoApplies(
                novelOn = false, globalOn = true,
                stars = 8, minStars = 7,
                read = true,
            ),
        )
        assertFalse(
            ChapterImages.autoApplies(
                novelOn = false, globalOn = true,
                stars = 0, minStars = 1,
                read = false,
            ),
        )
        assertTrue(
            ChapterImages.autoApplies(
                novelOn = false, globalOn = true,
                stars = 0, minStars = 0,
                read = false,
            ),
        )
        assertEquals(
            ChapterImages.AutoCadence(10, 5),
            ChapterImages.autoCadence(true, 10, 5, 20, 1),
        )
        assertEquals(
            ChapterImages.AutoCadence(20, 1),
            ChapterImages.autoCadence(false, 10, 5, 20, 1),
        )
    }

    @Test
    fun `a novel marked as read never gets automatic pictures`() {
        for (novelOn in listOf(true, false)) for (readingOnly in listOf(true, false)) {
            assertFalse(
                ChapterImages.autoApplies(
                    novelOn = novelOn, globalOn = true,
                    stars = 10, minStars = 0,
                    read = true,
                    current = true, readingOnly = readingOnly,
                ),
            )
        }
    }

    @Test
    fun `the reading option follows only the novel being read`() {
        assertTrue(
            ChapterImages.autoApplies(
                novelOn = false, globalOn = false,
                stars = 0, minStars = 7,
                read = false,
                current = true, readingOnly = true,
            ),
        )
        assertFalse(
            ChapterImages.autoApplies(
                novelOn = false, globalOn = true,
                stars = 10, minStars = 7,
                read = false,
                current = false, readingOnly = true,
            ),
        )
        assertTrue(
            ChapterImages.autoApplies(
                novelOn = true, globalOn = false,
                stars = 0, minStars = 7,
                read = false,
                current = false, readingOnly = true,
            ),
        )
        assertFalse(
            ChapterImages.autoApplies(
                novelOn = false, globalOn = false,
                stars = 10, minStars = 0,
                read = false,
                current = true, readingOnly = false,
            ),
        )
        assertTrue(
            ChapterImages.autoApplies(
                novelOn = false, globalOn = true,
                stars = 8, minStars = 7,
                read = false,
                current = false, readingOnly = false,
            ),
        )
    }

    @Test
    fun `defaults pick chapter 1 then every 20 counted from 0`() {
        val from = ChapterImages.AUTO_FROM_DEFAULT
        val every = ChapterImages.AUTO_EVERY_DEFAULT
        assertEquals(0, from)
        assertFalse(ChapterImages.due(0, from, every))
        assertTrue(ChapterImages.due(1, from, every))
        assertFalse(ChapterImages.due(2, from, every))
        assertTrue(ChapterImages.due(20, from, every))
        assertFalse(ChapterImages.due(21, from, every))
        assertTrue(ChapterImages.due(40, from, every))
        assertFalse(ChapterImages.due(41, from, every))
    }

    @Test
    fun `starting from 1 picks 1, 21, 41`() {
        assertTrue(ChapterImages.due(1, 1, 20))
        assertFalse(ChapterImages.due(20, 1, 20))
        assertTrue(ChapterImages.due(21, 1, 20))
        assertTrue(ChapterImages.due(41, 1, 20))
    }

    @Test
    fun `starting from 0 every 1 picks every chapter once`() {
        assertTrue((1..5).all { ChapterImages.due(it, 0, 1) })
        val chapters = (1..4).map { "Chapter $it.txt" }
        val taken = mutableListOf<String>()
        while (true) {
            val next = ChapterImages.nextDueName(chapters, 0, 1) { it in taken } ?: break
            taken += next
        }
        assertEquals(chapters, taken)
    }

    @Test
    fun `starting from 0 walks chapter 1 then the multiples of every`() {
        val chapters = (1..45).map { "Chapter $it.txt" }
        assertEquals(
            listOf("Chapter 1.txt", "Chapter 20.txt", "Chapter 40.txt"),
            ChapterImages.dueChapters(chapters, 0, 20),
        )
        assertEquals("Chapter 1.txt", ChapterImages.nextDueName(chapters, 0, 20) { false })
        assertEquals(
            "Chapter 20.txt",
            ChapterImages.nextDueName(chapters, 0, 20) { it == "Chapter 1.txt" },
        )
        assertEquals(
            "Chapter 40.txt",
            ChapterImages.nextDueName(chapters, 0, 20) {
                it == "Chapter 1.txt" || it == "Chapter 20.txt"
            },
        )
        assertEquals(
            null,
            ChapterImages.nextDueName(chapters.filter { it != "Chapter 20.txt" }, 0, 20) {
                it == "Chapter 1.txt"
            },
        )
    }

    @Test
    fun `a later start skips earlier chapters`() {
        assertFalse(ChapterImages.due(1, 5, 10))
        assertFalse(ChapterImages.due(4, 5, 10))
        assertTrue(ChapterImages.due(5, 5, 10))
        assertFalse(ChapterImages.due(6, 5, 10))
        assertFalse(ChapterImages.due(10, 5, 10))
        assertTrue(ChapterImages.due(15, 5, 10))
        assertTrue(ChapterImages.due(25, 5, 10))
    }

    @Test
    fun `every chapter from the start when the step is 1`() {
        assertTrue(ChapterImages.due(3, 3, 1))
        assertTrue(ChapterImages.due(4, 3, 1))
        assertFalse(ChapterImages.due(2, 3, 1))
    }

    @Test
    fun `a waiting chapter offers Poll image instead of Generate`() {
        assertEquals(ChapterImages.ImageAction.HIDE, ChapterImages.imageAction(true, null))
        assertEquals(ChapterImages.ImageAction.HIDE, ChapterImages.imageAction(true, 5L, now = 5L))
        assertEquals(ChapterImages.ImageAction.POLL, ChapterImages.imageAction(false, 5L, now = 4L + ChapterImages.ASK_AGAIN_MS))
        assertEquals(ChapterImages.ImageAction.GENERATE, ChapterImages.imageAction(false, 5L, now = 5L + ChapterImages.ASK_AGAIN_MS))
        assertEquals(ChapterImages.ImageAction.GENERATE, ChapterImages.imageAction(false, null))
    }

    @Test
    fun `a zero or negative step matches nothing`() {
        assertFalse(ChapterImages.due(1, 1, 0))
        assertFalse(ChapterImages.due(21, 1, 0))
        assertFalse(ChapterImages.due(1, 1, -20))
        assertFalse(ChapterImages.due(5, 0, 20))
        assertFalse(ChapterImages.due(5, -1, 20))
    }

    @Test
    fun `imageDocId is the tree-document id under the novel scenes folder`() {
        assertEquals(
            "primary:Novels/The Novel/scenes/Chapter 1.png",
            ChapterImages.imageDocId("primary:Novels", "The Novel", "Chapter 1.png"),
        )
        assertEquals(
            "primary:Novels/The Novel/scenes",
            ChapterImages.imageDocId("primary:Novels", "The Novel", ""),
        )
    }

    @Test
    fun `a stored document id is used as-is`() {
        assertEquals(
            "primary:Novels/The Novel/scenes/Chapter 1.png",
            ChapterImages.resolveImageDocId(
                "primary:Novels", "Other Name",
                "primary:Novels/The Novel/scenes/Chapter 1.png",
            ),
        )
        assertEquals(
            "primary:Novels/The Novel/scenes/Chapter 1.png",
            ChapterImages.resolveImageDocId("primary:Novels", "The Novel", "Chapter 1.png"),
        )
    }

    @Test
    fun `the picture slot and its placeholder keep the list from jumping`() {
        assertEquals(1100, ChapterImages.galleryImageSlot(2000, 120))
        assertEquals(800, ChapterImages.galleryImageSlot(2000, 120, 800))
        assertEquals(1100, ChapterImages.galleryImageSlot(2000, 120, 2000))
        assertEquals(120, ChapterImages.galleryImageSlot(100, 120))
        assertEquals(1, ChapterImages.galleryImageSlot(0, 0))
        assertEquals(450, ChapterImages.galleryPlaceholderH(800, 1100))
        assertEquals(1100, ChapterImages.galleryPlaceholderH(2000, 1100))
        assertEquals(56, ChapterImages.galleryPlaceholderH(100, 120))
        assertEquals(1, ChapterImages.galleryPlaceholderH(0, 0))
        assertEquals(450, ChapterImages.galleryDrawnH(800, 1600, 900, 1100))
        assertEquals(800, ChapterImages.galleryDrawnH(800, 800, 800, 1100))
        assertEquals(1100, ChapterImages.galleryDrawnH(800, 400, 800, 1100))
        assertEquals(1100, ChapterImages.galleryDrawnH(0, 1600, 900, 1100))
        assertEquals(1, ChapterImages.galleryDrawnH(800, 0, 0, 0))
    }

    @Test
    fun `the picture list names the chapter then the picture`() {
        assertEquals("The oath", ChapterImages.headingTitle("Chapter 21: The oath\nOnce…"))
        assertEquals("Tiêu Viêm", ChapterImages.headingTitle("Chương 5: Tiêu Viêm"))
        assertEquals("", ChapterImages.headingTitle("Chapter 21"))
        assertEquals("", ChapterImages.headingTitle("  \n"))
        assertEquals("21: The oath", ChapterImages.galleryChapterLine(21, "The oath"))
        assertEquals("21", ChapterImages.galleryChapterLine(21, "  "))
        assertEquals("21: Chapter 21", ChapterImages.galleryChapterLine(21, "", "Chapter 21"))
        assertEquals("21", ChapterImages.galleryChapterLine(21, "", "21"))
        assertEquals("Page 21", ChapterImages.galleryChapterLine(21, "Page 21"))
        assertEquals("The oath", ChapterImages.galleryChapterLine(Int.MAX_VALUE, "The oath", "notes"))
        assertEquals("notes", ChapterImages.galleryChapterLine(Int.MAX_VALUE, "", "notes"))
        assertEquals(
            "21: The oath\nA moth at the window",
            ChapterImages.galleryCaption(21, "The oath", "A moth at the window"),
        )
        assertEquals("21: The oath", ChapterImages.galleryCaption(21, "The oath", "  "))
        assertEquals("A moth at the window", ChapterImages.galleryCaption(0, "", "A moth at the window"))
        assertEquals(
            "21: The oath\nA moth at the window",
            ChapterImages.galleryCaption(21, " The oath ", "  A moth at the window  ", "21"),
        )
        assertEquals(
            "21: Chapter 21\nA moth at the window",
            ChapterImages.galleryCaption(21, "", "A moth at the window", "Chapter 21"),
        )
    }

    @Test
    fun `the list opens this chapter or the closest later pictured one`() {
        val pictured = listOf("Chapter 1.txt", "Chapter 21.txt", "Chapter 41.txt")
        val ordered = (1..50).map { "Chapter $it.txt" }
        assertEquals("Chapter 21.txt", ChapterImages.startImageChapter(ordered, pictured, "Chapter 21.txt"))
        assertEquals(
            "Chapter 21.txt",
            ChapterImages.startImageChapter(ordered, pictured, "Chapter 15.txt"),
        )
        assertEquals(
            "Chapter 21.txt",
            ChapterImages.startImageChapter(ordered, pictured, "Chapter 2.txt"),
        )
        assertEquals("Chapter 1.txt", ChapterImages.startImageChapter(ordered, pictured, "Chapter 1.txt"))
        assertEquals(null, ChapterImages.startImageChapter(ordered, emptyList(), "Chapter 1.txt"))
    }

    @Test
    fun `past the last picture the list opens the closest earlier one`() {
        val pictured = listOf("Chapter 1.txt", "Chapter 21.txt", "Chapter 41.txt")
        val ordered = (1..50).map { "Chapter $it.txt" }
        assertEquals(
            "Chapter 41.txt",
            ChapterImages.startImageChapter(ordered, pictured, "Chapter 46.txt"),
        )
        assertEquals(
            "Chapter 41.txt",
            ChapterImages.startImageChapter(ordered, pictured, "Chapter 50.txt"),
        )
        assertEquals(
            "Chapter 41.txt",
            ChapterImages.startImageChapter(ordered, pictured, "Chapter 99.txt"),
        )
        assertEquals(
            "Chapter 41.txt",
            ChapterImages.startImageChapter(ordered, pictured, "Epilogue.txt"),
        )
        assertEquals(
            "Chapter 41.txt",
            ChapterImages.startImageChapter(emptyList(), pictured, "Chapter 46.txt"),
        )
    }

    @Test
    fun `a stored Slack thread is enough to look up a missing picture`() {
        assertEquals(
            listOf("1.1"),
            ChapterImages.storedThreads("1.1", emptyList()),
        )
        assertEquals(
            listOf("1.1", "2.2"),
            ChapterImages.storedThreads("1.1", listOf("1.1", "2.2", "")),
        )
        assertEquals(emptyList<String>(), ChapterImages.storedThreads("", emptyList()))
    }

    @Test
    fun `a tap on the object-replacement char is a tap on the picture`() {
        assertTrue(ChapterImages.objectReplacementAt("A\uFFFC\nmore", 1))
        assertTrue(ChapterImages.objectReplacementAt("A\uFFFC\nmore", 2))
        assertFalse(ChapterImages.objectReplacementAt("A\uFFFC\nmore", 0))
        assertFalse(ChapterImages.objectReplacementAt("A\uFFFC\nmore", 3))
        assertFalse(ChapterImages.objectReplacementAt("no picture", 2))
        assertFalse(ChapterImages.imageAt("A\uFFFC\nmore", 1))
        assertFalse(ChapterImages.hasEmbeddedPicture("A\uFFFC\nmore"))
        assertFalse(ChapterImages.hasEmbeddedPicture("no picture"))
    }

    @Test
    fun `empty alt hides the caption`() {
        assertFalse(ChapterImages.showAlt(""))
        assertFalse(ChapterImages.showAlt("   "))
        assertTrue(ChapterImages.showAlt("A lantern in the rain"))
        assertTrue(
            ChapterImages.showAlt(
                "Prince Roland orders his officers to drive their steel " +
                    "river gunboat at full speed ahead from its compact command room.",
            ),
        )
    }

    @Test
    fun `savedOf keeps a trimmed alt`() {
        val desc = "Prince Roland orders his officers to drive their steel " +
            "river gunboat at full speed ahead from its compact command room."
        assertEquals("A lantern in the rain", ChapterImages.altText("  A lantern in the rain  "))
        assertEquals(desc, ChapterImages.altText("  $desc  "))
        assertEquals("", ChapterImages.altText(""))
        assertFalse(ChapterImages.showAlt(ChapterImages.altText("")))
        assertTrue(ChapterImages.showAlt(ChapterImages.altText(desc)))
    }

    /* THE DEFECT. The chapter list waited for synopsis-grid thumbs
       before showing the picture mark. The mark is the image column
       on the chapter row — the same read as the listing. */
    @Test
    fun `picture marks come from the chapter row image column`() {
        val rows = listOf(
            ChapterImage("Chapter 1.txt", "scenes/Chapter 1.png"),
            ChapterImage("Chapter 2.txt", ""),
            ChapterImage("Chapter 21.txt", "scenes/Chapter 21.png", "A lantern"),
            ChapterImage("", "orphan.png"),
        )
        assertEquals(
            setOf("Chapter 1.txt", "Chapter 21.txt"),
            ChapterImages.picturedChapters(rows),
        )
        assertEquals(emptySet<String>(), ChapterImages.picturedChapters(emptyList()))
    }


    @Test
    fun `picture logs name the novel and chapter`() {
        assertEquals(
            "Library of Heaven's Path, chapter 21",
            ChapterImages.describe("Library of Heaven's Path", "Chapter 21.txt"),
        )
        assertEquals(
            "Library of Heaven's Path, chapter 1",
            ChapterImages.describe("Library of Heaven's Path", "Chapter 1 - Prologue.txt"),
        )
        assertEquals("This novel, chapter 5", ChapterImages.describe("  ", "Chapter 5.txt"))
        assertEquals("My Book, notes", ChapterImages.describe("My Book", "notes.txt"))
    }

    @Test
    fun `picture logs report Slack results in words`() {
        assertEquals(
            "Checking Slack for pictures already made for Library of Heaven's Path — 24 chapters",
            ChapterImages.slackLookLine("Library of Heaven's Path", 24),
        )
        assertEquals(
            "Checking Slack for pictures already made for this novel — 1 chapter",
            ChapterImages.slackLookLine("", 1),
        )
        assertEquals(
            "Library of Heaven's Path: Slack has no picture yet for 24 chapters",
            ChapterImages.slackResultLine("Library of Heaven's Path", 0, 24),
        )
        assertEquals(
            "Library of Heaven's Path: Slack already had pictures for 2 chapters — saved",
            ChapterImages.slackResultLine("Library of Heaven's Path", 2, 0),
        )
        assertEquals(
            "Library of Heaven's Path: saved 1 chapter from Slack; 23 chapters still have none",
            ChapterImages.slackResultLine("Library of Heaven's Path", 1, 23),
        )
    }

    @Test
    fun `picture logs say how large a file is and how long a wait is`() {
        assertEquals("400 B", ChapterImages.sizeLabel(400))
        assertEquals("1 KB", ChapterImages.sizeLabel(1024))
        assertEquals("45 KB", ChapterImages.sizeLabel(45 * 1024))
        assertEquals("1.5 MB", ChapterImages.sizeLabel((1024 + 512) * 1024))
        assertEquals("about 1 minute", ChapterImages.waitLabel(20_000L))
        assertEquals("about 5 minutes", ChapterImages.waitLabel(5L * 60L * 1000L))
        assertEquals("about 50 minutes", ChapterImages.waitLabel(50L * 60L * 1000L))
        assertEquals("about 1 hour", ChapterImages.waitLabel(60L * 60L * 1000L))
        assertEquals("about 23 hours", ChapterImages.waitLabel(23L * 60L * 60L * 1000L))
        assertEquals("about 1 day", ChapterImages.waitLabel(24L * 60L * 60L * 1000L))
        assertEquals("about 31 days", ChapterImages.waitLabel(ChapterImages.ASK_AGAIN_MS))
    }

    @Test
    fun `an automatic attempt is kept only when Slack could not be reached`() {
        assertFalse(ChapterImages.slackOutOfReach(null))
        assertTrue(ChapterImages.slackOutOfReach(java.net.UnknownHostException("slack.com")))
        assertTrue(ChapterImages.slackOutOfReach(java.net.SocketTimeoutException("timeout")))
        assertTrue(ChapterImages.slackOutOfReach(javax.net.ssl.SSLException("handshake")))
        assertTrue(
            ChapterImages.slackOutOfReach(
                java.io.IOException("wrapped", java.net.ConnectException("refused")),
            ),
        )
        /* the phone left Wi-Fi in the middle of the call */
        assertTrue(ChapterImages.slackOutOfReach(java.net.SocketException("Software caused connection abort")))
        assertTrue(ChapterImages.slackOutOfReach(java.io.InterruptedIOException("timeout")))
        assertTrue(ChapterImages.slackOutOfReach(SlackPoster.ApiException("ratelimited")))
        /* Not the network: these chapters must not hold the queue. */
        assertFalse(ChapterImages.slackOutOfReach(java.io.IOException("This chapter is empty.")))
        assertFalse(ChapterImages.slackOutOfReach(SlackPoster.ApiException("invalid_auth")))
        assertFalse(ChapterImages.slackOutOfReach(IllegalStateException("closed")))
    }

    @Test
    fun `only a saved picture with no caption asks Slack for its description`() {
        val chapters = listOf(
            "Chapter 1.txt", "Chapter 2.txt", "Chapter 3.txt", "Chapter 4.txt", "Chapter 5.txt",
        )
        val linked = mapOf(
            "Chapter 5.txt" to ("scenes/5.png" to ""),
            "Chapter 2.txt" to ("scenes/2.png" to "A ship at dawn"),
            "Chapter 3.txt" to ("scenes/3.png" to "   "),
        )
        /* 1 and 4 have no picture, 2 has a caption, 3 and 5 are blank;
           the novel's own order wins over the map's. */
        assertEquals(
            listOf("Chapter 3.txt", "Chapter 5.txt"),
            ChapterImages.blankCaptions(chapters, linked, emptySet()),
        )
        assertEquals(
            emptyList<String>(),
            ChapterImages.blankCaptions(chapters, emptyMap(), emptySet()),
        )
    }

    @Test
    fun `a blank caption is looked up automatically once per picture`() {
        val looked = setOf(ChapterImages.captionLookEntry("Chapter 3.txt", "scenes/3.png"))
        assertTrue(ChapterImages.captionLookDue("Chapter 3.txt", "scenes/3.png", "", emptySet()))
        assertFalse(ChapterImages.captionLookDue("Chapter 3.txt", "scenes/3.png", " ", looked))
        /* a renumbered chapter keeps its png's name but is due once more */
        assertTrue(ChapterImages.captionLookDue("Chapter 4.txt", "scenes/3.png", "", looked))
        assertFalse(ChapterImages.captionLookDue("Chapter 3.txt", "scenes/3.png", "A ship at dawn", emptySet()))
        assertFalse(ChapterImages.captionLookDue("Chapter 3.txt", "", "", emptySet()))
    }

    @Test
    fun `a spent caption look leaves the chapter out of the automatic list`() {
        val chapters = listOf("Chapter 1.txt", "Chapter 2.txt", "Chapter 3.txt", "Chapter 4.txt")
        val linked = mapOf(
            "Chapter 4.txt" to ("scenes/4.png" to ""),
            "Chapter 2.txt" to ("scenes/2.png" to ""),
            "Chapter 3.txt" to ("scenes/3.png" to ""),
        )
        val looked = setOf(ChapterImages.captionLookEntry("Chapter 3.txt", "scenes/3.png"))
        assertEquals(
            listOf("Chapter 2.txt", "Chapter 4.txt"),
            ChapterImages.blankCaptions(chapters, linked, looked),
        )
    }

    /* A replaced picture usually takes its old one's file name, so the
       entry alone cannot tell them apart: the save forgets the
       chapter's entries, and these say which ones those are. */
    @Test
    fun `a caption look entry keeps only the picture's file name`() {
        assertEquals(
            "Chapter 3.txt/Chapter 3.png",
            ChapterImages.captionLookEntry("Chapter 3.txt", "primary:Novels/Book/scenes/Chapter 3.png"),
        )
        assertEquals("Chapter 3.txt/3.png", ChapterImages.captionLookEntry("Chapter 3.txt", "scenes/3.png"))
        assertEquals("Chapter 3.txt/3.png", ChapterImages.captionLookEntry("Chapter 3.txt", "primary:3.png"))
        assertEquals("Chapter 3.txt/3.png", ChapterImages.captionLookEntry("Chapter 3.txt", "3.png"))
    }

    @Test
    fun `a new picture forgets only its own chapter's looks`() {
        val mine = ChapterImages.captionLookEntry("Chapter 3.txt", "scenes/3.png")
        val mineToo = ChapterImages.captionLookEntry("Chapter 3.txt", "scenes/Chapter 3-2.png")
        val longer = ChapterImages.captionLookEntry("Chapter 33.txt", "scenes/3.png")
        val looked = setOf(mine, mineToo, longer)
        assertEquals(setOf(longer), ChapterImages.dropCaptionLooks(looked, "Chapter 3.txt"))
        assertEquals(looked, ChapterImages.dropCaptionLooks(looked, "Chapter 3"))
        assertEquals(setOf(mine, mineToo), ChapterImages.dropCaptionLooks(looked, "Chapter 33.txt"))
        /* nothing dropped: an equal set, so nothing is written */
        assertEquals(looked, ChapterImages.dropCaptionLooks(looked, "Chapter 4.txt"))
    }

    @Test
    fun `only a full answer with its picture saved spends the caption look`() {
        val png = byteArrayOf(1, 2, 3)
        val blank = SlackPoster.Existing(png, listOf("1.1"), alt = "")
        val nothing = SlackPoster.Existing(null, listOf("1.1"))
        val partial = SlackPoster.Existing(png, listOf("1.1"), alt = "", complete = false)
        /* answered with no description: spent, so it is not asked again */
        assertTrue(ChapterImages.captionLookSpent(blank, saveFailed = false))
        assertTrue(ChapterImages.captionLookSpent(nothing, saveFailed = false))
        assertFalse(ChapterImages.captionLookSpent(blank, saveFailed = true))
        assertFalse(ChapterImages.captionLookSpent(partial, saveFailed = false))
    }

    @Test
    fun `no picture is asked for a chapter before the one last read aloud`() {
        val chapters = (1..60).map { "Chapter $it.txt" }
        fun next(at: Int, of: List<String> = chapters, last: Int = 0, had: Set<String> = emptySet()) =
            ChapterImages.nextDueName(of, 0, 20, last, at) { it in had }
        assertEquals("Chapter 1.txt", next(0))
        assertEquals("Chapter 1.txt", next(1))
        assertEquals("Chapter 20.txt", next(2))
        assertEquals("Chapter 20.txt", next(20))
        assertEquals("Chapter 40.txt", next(21))
        /* gone back to an older chapter */
        assertEquals("Chapter 20.txt", next(5, had = setOf("Chapter 40.txt")))
        /* a read chapter that is not on the phone holds nothing back */
        assertEquals("Chapter 40.txt", next(21, of = chapters - "Chapter 20.txt"))
        assertEquals(null, next(61))
        assertEquals("Chapter 58.txt", next(58, last = 5, had = setOf("Chapter 60.txt")))
    }
}
