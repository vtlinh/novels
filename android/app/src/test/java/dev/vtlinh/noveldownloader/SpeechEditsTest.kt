package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/* Built-in speech edits applied to a sentence before TTS speaks it.

   "No. 12" is a number. Google reads the abbreviation as "no", so the
   default rule rewrites it to "number 12". The sentence splitter has
   to keep the two halves together or this rule never sees them. */
class SpeechEditsTest {

    private val defaults = SpeechEdits.defaults.mapNotNull { it.compiled() }

    private fun spoken(text: String) = SpeechText.apply(defaults, text)

    /* THE DEFECT. TTS said "no 12" for the printed "No. 12". */
    @Test
    fun `No-dot before a number is spoken as number`() {
        assertEquals("number 12 was waiting.", spoken("No. 12 was waiting."))
        assertEquals("Room number 5 is locked.", spoken("Room No. 5 is locked."))
        assertEquals("number 7", spoken("No.7"))
        assertEquals("number 3", spoken("NO. 3"))
    }

    @Test
    fun `a lone No-dot is still not read as no-period`() {
        assertEquals("No; She left.", spoken("No. She left."))
    }

    /* THE DEFECT. "Mt. Tai" was split, and the half the engine did see
       was not "Mount". The title abbreviations are expanded the same way
       Mr. and Dr. already were, now that the splitter leaves them whole. */
    @Test
    fun `Mt-dot is spoken as Mount`() {
        assertEquals(
            "a pebble and Mount Tai!",
            spoken("a pebble and Mt. Tai!"),
        )
        assertEquals("Mount Elgin", spoken("Mt. Elgin"))
        assertEquals("Mount Tai", spoken("mt. Tai"))
    }

    @Test
    fun `a title and the name after it are both spoken`() {
        assertEquals("Mister Liang, the car is ready.", spoken("Mr. Liang, the car is ready."))
        assertEquals("Doctor Watson narrated it.", spoken("Dr. Watson narrated it."))
        assertEquals("Mrs Li paused.", spoken("Mrs. Li paused."))
        assertEquals("Saint John cycle.", spoken("St. John cycle."))
        assertEquals("Captain Knox's journal.", spoken("Capt. Knox's journal."))
        assertEquals("Colonel Grangerford was a gentleman.", spoken("Col. Grangerford was a gentleman."))
        assertEquals("Reverend Allen thought so.", spoken("Rev. Allen thought so."))
        assertEquals("Messieurs Chaplin and Walker.", spoken("Messrs. Chaplin and Walker."))
        assertEquals("versus magic casters.", spoken("vs. magic casters."))
        assertEquals("77 feet wide.", spoken("77 ft. wide."))
        assertEquals("Fort Worth", spoken("Ft. Worth"))
        assertEquals("6:00 a m sharp.", spoken("6:00 a.m. sharp."))
        assertEquals("in the U S Army.", spoken("in the U.S. Army."))
        assertEquals("Volume 93, September.", spoken("Vol. 93, September."))
        assertEquals("Boston, Jan 7th, 1839.", spoken("Boston, Jan. 7th, 1839."))
        assertEquals("etcetera and more.", spoken("etc. and more."))
        assertEquals("Figure 1 is tied.", spoken("Fig. 1 is tied."))
        assertEquals(
            "a freshly cracked fig. For a long time.",
            spoken("a freshly cracked fig. For a long time."),
        )
    }

    private fun regexRule(id: String, pattern: String, replace: String) =
        SpeechEdit(id, "", 2, false, pattern, replace, true, false)

    /* THE DEFECT. The keyboard put a space after the typed quote, and only
       the quote that ends the sentence is followed by one. */
    @Test
    fun `a typed quote with a trailing space replaces every quote`() {
        val line = "\"Understood. Won\"t Lord Fischer have some?\""
        val asTyped = regexRule("u1", "\" ", "'").compiled()!!
        assertEquals(
            "\"Understood. Won\"t Lord Fischer have some?'",
            SpeechText.apply(listOf(asTyped), line),
        )
        val trimmed = regexRule("u1", SpeechEdits.typedPattern("\" "), "'").compiled()!!
        assertEquals(
            "'Understood. Won't Lord Fischer have some?'",
            SpeechText.apply(listOf(trimmed), line),
        )
    }

    @Test
    fun `a novel's version takes its rule's slot and nothing else`() {
        val global = listOf(regexRule("a", "x", "1"), regexRule("b", "y", "2"))
        val novel = mapOf(
            "b" to regexRule("b", "y", "two").copy(enabled = false),
            "gone" to regexRule("gone", "z", "3"),
        )
        val out = SpeechEdits.forNovel(global, novel)
        assertEquals(listOf("a", "b"), out.map { it.id })
        assertEquals(listOf("1", "two"), out.map { it.replace })
        assertEquals(listOf(true, false), out.map { it.enabled })
        assertEquals(global, SpeechEdits.forNovel(global, emptyMap()))
    }

    @Test
    fun `a rule added for one novel is skipped everywhere else`() {
        val own = regexRule("n", "x", "1").copy(novel = "novel-a")
        assertEquals(true, own.appliesTo("novel-a"))
        assertEquals(false, own.appliesTo("novel-b"))
        assertEquals(false, own.appliesTo(null))
        assertEquals(true, regexRule("g", "x", "1").appliesTo("novel-b"))
    }

    /* THE DEFECT. Match whole words was checked on a regular expression,
       and the test line "Cooldown: 30 se" still became "Cooldown: 30
       secondse". The "s" is the start of a word, not a word of its own. */
    @Test
    fun `a whole-word regex does not match inside a longer word`() {
        val rule = regexRule("u", "(\\d+) s", "$1 seconds").copy(wholeWord = true)
        fun spoken(text: String) = SpeechText.apply(listOf(rule.compiled()!!), text)
        assertEquals("Cooldown: 30 se", spoken("Cooldown: 30 se"))
        assertEquals("Cooldown: 30 seconds", spoken("Cooldown: 30 seconds"))
        assertEquals("x30 s", spoken("x30 s"))
        assertEquals("Cooldown: 30 seconds", spoken("Cooldown: 30 s"))
        assertEquals("Cooldown: 30 seconds.", spoken("Cooldown: 30 s."))
        assertEquals("Cooldown: 30 seconds left", spoken("Cooldown: 30 s left"))
        assertEquals("5 seconds and 10 seconds", spoken("5 s and 10 s"))
    }

    @Test
    fun `the same regex without whole words still matches a prefix`() {
        val rule = regexRule("u", "(\\d+) s", "$1 seconds")
        assertEquals(
            "Cooldown: 30 secondse",
            SpeechText.apply(listOf(rule.compiled()!!), "Cooldown: 30 se"),
        )
    }

    /* Export bakes the boundaries into the pattern and import reads the
       flag back as off. The spoken result has to survive that round trip,
       because a backup is how these rules are restored. */
    @Test
    fun `a whole-word regex matches the same after a backup round-trip`() {
        val rule = regexRule("u", "(\\d+) s", "$1 seconds").copy(wholeWord = true)
        val imported = SpeechEdits.parse(SpeechEdits.export(listOf(rule))).single()
        val samples = listOf("Cooldown: 30 se", "Cooldown: 30 s", "Cooldown: 30 seconds")
        for (sample in samples) {
            assertEquals(
                SpeechText.apply(listOf(rule.compiled()!!), sample),
                SpeechText.apply(listOf(imported.compiled()!!), sample),
            )
        }
    }

    /* THE DEFECT. The backup spelled a whole-word literal its own way, so a
       lone quote came back matching only between two letters, and dots printed
       with gaps matched nothing at all. */
    @Test
    fun `a whole-word literal matches the same after a backup round-trip`() {
        for (pattern in listOf("'", "\"", "Mc", "end. . .of")) for (type in 0..1) {
            val rule = SpeechEdit("u", "", type, true, pattern, "X", true, false)
            val imported = SpeechEdits.parse(SpeechEdits.export(listOf(rule))).single()
            for (sample in listOf("'Go,' he said, don't", "\"Go,\" MC and Mc", "the end. . .of it")) {
                assertEquals(
                    "$pattern in $sample",
                    SpeechText.apply(listOf(rule.compiled()!!), sample),
                    SpeechText.apply(listOf(imported.compiled()!!), sample),
                )
            }
        }
    }

    @Test
    fun `a backup keeps quotes and switched-off rules`() {
        val rule = regexRule("u", "\"+\\s", "say \"it\"").copy(enabled = false)
        val back = SpeechEdits.parse("; note\n\"no replacement\"\n" + SpeechEdits.export(listOf(rule))).single()
        assertEquals(rule.copy(id = back.id), back)
        assertEquals("", SpeechEdits.parse("\"a\" \"\"").single().replace)
    }

    @Test
    fun `a whole-word literal still matches only the whole word`() {
        val rule = SpeechEdit("u", "", 1, true, "se", "seconds", true, false)
        assertEquals("30 seconds", SpeechText.apply(listOf(rule.compiled()!!), "30 se"))
        assertEquals("30 seconds", SpeechText.apply(listOf(rule.compiled()!!), "30 seconds"))
    }

    private fun edit(
        id: String,
        pattern: String,
        replace: String,
        enabled: Boolean = true,
        novel: String? = null,
        title: String = "",
    ) = SpeechEdit(id, title, 2, false, pattern, replace, enabled, false, novel)

    /* THE DEFECT this search is for: the row shows "\bMr\.\s", and typing
       the text from the page — "Mr." — used to match nothing. */
    @Test
    fun `typing Mr-dot finds the Mister rule and not Mrs`() {
        val mr = SpeechEdits.defaults.first { it.pattern == "\\bMr\\.\\s" }
        assertFalse(mr.pattern.contains("Mr."))
        assertTrue(SpeechEdits.matchesSearch(mr, "  Mr. "))
        assertFalse(SpeechEdits.matchesSearch(
            SpeechEdits.defaults.first { it.pattern == "\\bMrs\\." },
            "Mr.",
        ))
        assertEquals(
            listOf("\\bMr\\.\\s"),
            SpeechEdits.defaults.filter { SpeechEdits.matchesSearch(it, "Mister") }.map { it.pattern },
        )
    }

    @Test
    fun `a price in a plain edit is found by its text`() {
        val price = SpeechEdit("p", "", 0, false, "forty", "\$40", true, false)
        assertTrue(SpeechEdits.matchesSearch(price, "He paid \$40 for it."))
    }

    @Test
    fun `book text finds the edit that would speak it`() {
        fun patterns(q: String) =
            SpeechEdits.defaults.filter { SpeechEdits.matchesSearch(it, q) }.map { it.pattern }
        assertEquals(listOf("\\bMr\\.\\s"), patterns("Mr. Liang, the car is ready."))
        assertEquals(listOf("\\bMrs\\."), patterns("Mrs. Li paused."))
        assertEquals(listOf("\\bDr\\.\\s"), patterns("Doctor Watson narrated it."))
        assertEquals(listOf("(?i)\\bMt\\.\\s*"), patterns("a pebble and Mt. Tai!"))
        assertEquals(listOf("(?i)\\betc\\."), patterns("etcetera and more."))
    }

    @Test
    fun `a blank search matches every edit and a title is ignored`() {
        val titled = edit("a", "x", "y", title = "Silence links")
        assertTrue(SpeechEdits.matchesSearch(titled, ""))
        assertTrue(SpeechEdits.matchesSearch(titled, "   "))
        assertFalse(SpeechEdits.matchesSearch(titled, "silence"))
        assertTrue(SpeechEdits.defaults.none { SpeechEdits.matchesSearch(it, "Silence") })
    }

    @Test
    fun `search does not join the pattern and the replacement`() {
        val rule = edit("a", "ab", "cd")
        assertFalse(SpeechEdits.matchesSearch(rule, "bc"))
        assertTrue(SpeechEdits.matchesSearch(rule, "AB"))
        assertTrue(SpeechEdits.matchesSearch(rule, "CD"))
    }

    @Test
    fun `a one-letter pattern does not match every sentence containing that letter`() {
        val rule = edit("u", "a", "the")
        assertFalse(SpeechEdits.matchesSearch(rule, "a cat sat"))
        assertTrue(SpeechEdits.matchesSearch(rule, "a"))
        assertTrue(SpeechEdits.matchesSearch(rule, "the"))
    }

    @Test
    fun `a blank search lists this novel's edits and keeps their indexes`() {
        val list = listOf(
            edit("a", "alpha", "1"),
            edit("b", "beta", "2", novel = "other"),
            edit("c", "gamma", "3", enabled = false),
        )
        val rows = SpeechEdits.visibleRows(list, "this", emptySet(), hideInactive = false, query = "  ")
        assertEquals(listOf(0, 2), rows.rows.map { it.first })
        assertEquals(listOf("a", "c"), rows.rows.map { it.second.id })
        assertEquals(2, rows.shown)
        assertEquals(1, rows.enabled)
        assertEquals(0, rows.hidden)
        assertEquals(0, rows.unmatched)
        assertEquals(0, rows.forNovel)
    }

    @Test
    fun `another novel's edit is not searched or counted`() {
        val list = listOf(
            edit("mine", "alpha", "1", novel = "this"),
            edit("theirs", "alpha", "2", novel = "other"),
        )
        val rows = SpeechEdits.visibleRows(list, "this", emptySet(), false, "alpha")
        assertEquals(listOf("mine"), rows.rows.map { it.second.id })
        assertEquals(1, rows.shown)
        assertEquals(1, rows.forNovel)
        assertEquals(0, rows.unmatched)
    }

    @Test
    fun `a per-novel version counts as only for this novel`() {
        val list = listOf(edit("a", "alpha", "one"))
        val rows = SpeechEdits.visibleRows(list, "book", setOf("a"), false, "")
        assertEquals(1, rows.forNovel)
        assertEquals(
            "Enabled 1 of 1  ·  1 only for this novel",
            SpeechEdits.footer(rows, 0, ""),
        )
    }

    @Test
    fun `hide inactive drops a turned-off edit until a search asks for it`() {
        val list = listOf(
            edit("on", "alpha", "1"),
            edit("off", "beta", "2", enabled = false),
        )
        val hidden = SpeechEdits.visibleRows(list, null, emptySet(), hideInactive = true, query = "")
        assertEquals(listOf(0), hidden.rows.map { it.first })
        assertEquals(1, hidden.hidden)
        assertEquals(
            "Enabled 1 of 2  ·  1 hidden  ·  2 selected",
            SpeechEdits.footer(hidden, 2, "   "),
        )
        assertNull(SpeechEdits.emptyText(true, hidden, ""))

        val found = SpeechEdits.visibleRows(list, null, emptySet(), hideInactive = true, query = "beta")
        assertEquals(listOf(1), found.rows.map { it.first })
        assertEquals(listOf(false), found.rows.map { it.second.enabled })
        assertEquals(0, found.hidden)
        assertEquals(1, found.unmatched)
        assertEquals("1 match  ·  Enabled 1 of 2", SpeechEdits.footer(found, 0, "beta"))
    }

    @Test
    fun `search keeps the index into the full list`() {
        val list = listOf(
            edit("a", "alpha", "1"),
            edit("b", "middle", "2"),
            edit("c", "alpha two", "3"),
        )
        val found = SpeechEdits.visibleRows(list, null, emptySet(), false, "alpha")
        assertEquals(listOf(0, 2), found.rows.map { it.first })
        assertEquals(listOf("1", "3"), found.rows.map { it.second.replace })
        assertEquals("2 matches  ·  Enabled 3 of 3", SpeechEdits.footer(found, 0, "alpha"))
    }

    @Test
    fun `nothing matching says so`() {
        val list = listOf(edit("a", "alpha", "1"))
        val rows = SpeechEdits.visibleRows(list, null, emptySet(), false, "zzz")
        assertTrue(rows.rows.isEmpty())
        assertEquals(1, rows.unmatched)
        assertEquals("No edits match.", SpeechEdits.emptyText(true, rows, "zzz"))
        assertEquals("0 matches  ·  Enabled 1 of 1", SpeechEdits.footer(rows, 0, "zzz"))
    }

    @Test
    fun `an empty list says how to add one, and defaults say there are none`() {
        val rows = SpeechEdits.visibleRows(emptyList(), null, emptySet(), false, "")
        assertEquals("No custom edits yet. Tap + to add one.", SpeechEdits.emptyText(true, rows, ""))
        assertEquals("No default edits.", SpeechEdits.emptyText(false, rows, ""))
    }

    @Test
    fun `hiding every inactive edit keeps the old empty line`() {
        val list = listOf(edit("a", "alpha", "1", enabled = false))
        val rows = SpeechEdits.visibleRows(list, null, emptySet(), true, "")
        assertEquals(
            "All 1 edits here are inactive (hidden by the ⋮ filter).",
            SpeechEdits.emptyText(false, rows, ""),
        )
    }

    @Test
    fun `a selected row the search hid is dropped`() {
        val rows = listOf(0 to edit("a", "a", "1"), 2 to edit("c", "c", "3"))
        assertEquals(sortedSetOf(0, 2), SpeechEdits.selectionOnScreen(listOf(0, 1, 2), rows))
        assertEquals(sortedSetOf<Int>(), SpeechEdits.selectionOnScreen(listOf(1), emptyList()))
    }

    @Test
    fun `opened with no novel, a novel-only rule stays off the list`() {
        val list = listOf(edit("g", "alpha", "1"), edit("n", "alpha", "2", novel = "book"))
        val rows = SpeechEdits.visibleRows(list, null, emptySet(), false, "alpha")
        assertEquals(listOf("g"), rows.rows.map { it.second.id })
        assertEquals(1, rows.shown)
    }

    @Test
    fun `a dollar or a backslash in a plain rule is said as it is written`() {
        for (wholeWord in listOf(false, true)) {
            val rule = SpeechEdit("u1", "", 0, wholeWord, "bucks", "US$ \\ 1", enabled = true, isDefault = false)
            for (r in listOf(rule, SpeechEdits.parse(SpeechEdits.export(listOf(rule))).single())) {
                assertEquals(
                    "ten US$ \\ 1", SpeechText.apply(listOf(r.compiled()!!), "ten Bucks", sayNumbers = false),
                )
            }
        }
    }
}
