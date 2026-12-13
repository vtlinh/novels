package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/* ChatGPT always names the file {hash}.png. A stub without that name
   does not match — hydrate first, then this check. */
class SlackPosterTest {

    @Test
    fun `the asked-for hash png matches`() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertTrue(SlackPoster.fileMatchesHash(hash, "$hash.png", ""))
        assertTrue(SlackPoster.fileMatchesHash(hash, "", "$hash.png"))
        assertTrue(SlackPoster.fileMatchesHash(hash.uppercase(), "$hash.png", ""))
        assertFalse(SlackPoster.fileMatchesHash(hash, "$hash.txt", ""))
        assertFalse(SlackPoster.fileMatchesHash(hash, "other.png", ""))
    }

    @Test
    fun `a generic image png does not match`() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertFalse(SlackPoster.fileMatchesHash(hash, "image.png", "generated image"))
        assertFalse(SlackPoster.fileMatchesHash(hash, "${hash}_image.png", "scene"))
        assertFalse(SlackPoster.fileMatchesHash(hash, "", ""))
    }

    @Test
    fun `the asked-for hash txt matches only as txt`() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertTrue(SlackPoster.fileMatchesTxt(hash, "$hash.txt", ""))
        assertTrue(SlackPoster.fileMatchesTxt(hash, "", "$hash.txt"))
        assertFalse(SlackPoster.fileMatchesTxt(hash, "$hash.png", ""))
        assertFalse(SlackPoster.fileMatchesTxt(hash, "other.txt", ""))
        assertFalse(SlackPoster.fileMatchesHash(hash, "$hash.txt", ""))
    }

    @Test
    fun `channel history uses the message ts as the txt thread`() {
        val hash = "5dc9a2e5732e7789f3edd21debdfa4519c2c16003ba4ac3ccb800e6c2caca186"
        val first = SlackPoster.HistoryMsg(
            "1789014134.537779",
            files = listOf(SlackPoster.NamedFile("$hash.txt")),
        )
        val second = SlackPoster.HistoryMsg(
            "1789043986.891699",
            files = listOf(SlackPoster.NamedFile("$hash.txt")),
        )
        val other = SlackPoster.HistoryMsg(
            "1789040000.000000",
            files = listOf(SlackPoster.NamedFile("9dbbc0ca.txt")),
        )
        assertEquals(
            listOf("1789014134.537779", "1789043986.891699"),
            SlackPoster.historyTxtThreads(listOf(first, second, other), hash),
        )
    }

    @Test
    fun `a reply with the txt uses the parent thread ts`() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val reply = SlackPoster.HistoryMsg(
            ts = "1789015000.000001",
            threadTs = "1789014134.537779",
            files = listOf(SlackPoster.NamedFile("$hash.txt")),
        )
        assertEquals(
            listOf("1789014134.537779"),
            SlackPoster.historyTxtThreads(listOf(reply), hash),
        )
    }

    @Test
    fun `one catalog list matches every missing hash`() {
        val a = "5dc9a2e5732e7789f3edd21debdfa4519c2c16003ba4ac3ccb800e6c2caca186"
        val b = "9dbbc0ca1896d555c9e96772c55780ca9f6722c227647bd76abab0b18a"
        val hist = listOf(
            SlackPoster.HistoryMsg("1.1", files = listOf(SlackPoster.NamedFile("$a.txt"))),
            SlackPoster.HistoryMsg("2.2", files = listOf(SlackPoster.NamedFile("$b.txt"))),
        )
        val files = listOf(
            SlackPoster.NamedFile("$a.png", threadTs = "1.1"),
            SlackPoster.NamedFile("$b.txt", threadTs = "2.2"),
        )
        val hitA = SlackPoster.catalogHit(hist, files, a)
        val hitB = SlackPoster.catalogHit(hist, files, b)
        assertEquals("$a.png", hitA.pngName)
        assertEquals(listOf("1.1"), hitA.threads)
        assertEquals(null, hitB.pngName)
        assertEquals(listOf("2.2"), hitB.threads)
    }

    @Test
    fun `a png in history is not a posted chapter`() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val png = SlackPoster.HistoryMsg(
            "1789015000.000001",
            files = listOf(SlackPoster.NamedFile("$hash.png")),
        )
        assertEquals(emptyList<String>(), SlackPoster.historyTxtThreads(listOf(png), hash))
    }

    @Test
    fun `a private-channel join error stays off the log`() {
        assertTrue(SlackPoster.expectedJoinMiss("method_not_supported_for_channel_type"))
        assertTrue(SlackPoster.expectedJoinMiss("missing_scope"))
        assertFalse(SlackPoster.expectedJoinMiss("channel_not_found"))
        assertFalse(SlackPoster.expectedJoinMiss("not_in_channel"))
        assertEquals(
            null,
            SlackPoster.slackErrorLog(
                "/api/conversations.join",
                "method_not_supported_for_channel_type",
            ),
        )
        assertEquals(
            null,
            SlackPoster.slackErrorLog("/api/conversations.join", "missing_scope"),
        )
        assertEquals(
            "slack /api/conversations.join channel_not_found",
            SlackPoster.slackErrorLog("/api/conversations.join", "channel_not_found"),
        )
        assertEquals(
            "slack /api/conversations.history method_not_supported_for_channel_type",
            SlackPoster.slackErrorLog(
                "/api/conversations.history",
                "method_not_supported_for_channel_type",
            ),
        )
        assertNull(
            SlackPoster.slackErrorLog("/api/files.info", "ratelimited"),
        )
        assertEquals(
            "slack /api/files.info file_not_found",
            SlackPoster.slackErrorLog("/api/files.info", "file_not_found"),
        )
    }

    @Test
    fun `Slack wait seconds come from Retry-After and then give up`() {
        assertEquals(
            12_000L,
            SlackPoster.slackRetryWaitMs("ratelimited", 429, "12", 0),
        )
        assertEquals(
            10_000L,
            SlackPoster.slackRetryWaitMs("ratelimited", 200, null, 0),
        )
        assertEquals(
            30_000L,
            SlackPoster.slackRetryWaitMs("ratelimited", 429, "90", 1),
        )
        assertNull(SlackPoster.slackRetryWaitMs("ratelimited", 429, "12", 2))
        assertNull(SlackPoster.slackRetryWaitMs("file_not_found", 200, "12", 0))
    }

    @Test
    fun `missing_scope names the read scopes`() {
        val msg = SlackPoster.describe("missing_scope")
        assertTrue(msg.contains("files:read"))
        assertTrue(msg.contains("groups:history"))
        assertTrue(msg.contains("reinstall"))
    }

    @Test
    fun `file alt prefers alt_txt then a real title`() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(
            "A lantern in the rain",
            SlackPoster.fileAlt("A lantern in the rain", "other title", "$hash.png"),
        )
        assertEquals(
            "A lantern in the rain",
            SlackPoster.fileAlt("", "A lantern in the rain", "$hash.png"),
        )
        assertEquals("", SlackPoster.fileAlt("", "", "$hash.png"))
        assertEquals("", SlackPoster.fileAlt("$hash.png", "$hash.png", "$hash.png"))
        assertEquals("", SlackPoster.fileAlt("tedair.gif", "tedair.gif", "tedair.gif"))
        assertEquals("", SlackPoster.fileAlt("", "$hash.png", ""))
    }

    /* files.info example from docs.slack.dev — alt_txt is present
       and equals the filename when there is no Image description.
       The field is there, so do not ask files.info again. */
    @Test
    fun `files info filename placeholder counts as empty`() {
        assertEquals("", SlackPoster.fileAlt("tedair.gif", "tedair.gif", "tedair.gif"))
        assertFalse(SlackPoster.needsFileInfo("F0S43PZDF", "", hasAltField = true))
    }

    /* files.list example omits alt_txt entirely, even when the Slack
       UI shows Image description. Catalog hydrate used to stop here. */
    @Test
    fun `files list without alt_txt needs files info`() {
        val hash = "d5061ff1cf483c6cab285c9489dd3d8253ef05d6cd6733b4f49918560905f67b"
        assertEquals("", SlackPoster.fileAlt("", "$hash.png", "$hash.png"))
        assertTrue(SlackPoster.needsFileInfo("F0C11BMN49G", "", hasAltField = false))
        assertFalse(SlackPoster.needsFileInfo("", "", hasAltField = false))
    }

    /* ChatGPT's Image description as files.info returns it — the
       field Slack's UI labels Image description. */
    @Test
    fun `files info image description is stored and shown`() {
        val hash = "d5061ff1cf483c6cab285c9489dd3d8253ef05d6cd6733b4f49918560905f67b"
        val desc = "Prince Roland orders his officers to drive their steel " +
            "river gunboat at full speed ahead from its compact command room."
        assertEquals(desc, SlackPoster.fileAlt(desc, "$hash.png", "$hash.png"))
        assertFalse(SlackPoster.needsFileInfo("F0C11BMN49G", desc, hasAltField = true))
    }

    @Test
    fun `file alt reads alt_text when alt_txt is missing`() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(
            "A lantern in the rain",
            SlackPoster.fileAlt("", "A lantern in the rain", "$hash.png", "$hash.png"),
        )
        assertEquals(
            "A lantern in the rain",
            SlackPoster.fileAlt("A lantern in the rain", "other", "$hash.png", "$hash.png"),
        )
        assertFalse(
            SlackPoster.needsFileInfo(
                "F123",
                "A lantern in the rain",
                hasAltField = true,
            ),
        )
    }

    /* Image blocks store the caption as alt_text, not on the slim
       slack_file stub. Copy it across so fileAlt / needsFileInfo
       see it without a second files.info look. */
    @Test
    fun `an image block alt_text is copied onto the file stub`() {
        assertEquals(
            "A lantern in the rain",
            SlackPoster.blockAltToCopy("", "", "A lantern in the rain"),
        )
        assertEquals("", SlackPoster.blockAltToCopy("already", "", "A lantern in the rain"))
        assertEquals("", SlackPoster.blockAltToCopy("", "already", "A lantern in the rain"))
        assertEquals("", SlackPoster.blockAltToCopy("", "", "   "))
        val alt = SlackPoster.blockAltToCopy("", "", "A lantern in the rain")
        assertEquals(alt, SlackPoster.fileAlt("", alt, "", ""))
        assertFalse(SlackPoster.needsFileInfo("F123", alt, hasAltField = true))
    }

    @Test
    fun `a denied look is a png miss with a read error`() {
        assertTrue(SlackPoster.lookDenied(null, "missing_scope"))
        assertTrue(SlackPoster.lookDenied(null, "not_in_channel"))
        assertTrue(SlackPoster.lookDenied(null, "channel_not_found"))
        assertFalse(SlackPoster.lookDenied(ByteArray(1), "missing_scope"))
        assertFalse(SlackPoster.lookDenied(null, null))
        assertFalse(SlackPoster.lookDenied(null, ""))
        assertFalse(SlackPoster.lookDenied(null, "service_unavailable"))
        assertFalse(SlackPoster.lookDenied(null, "ratelimited"))
    }

    @Test
    fun `a missing look is a completed Slack query with no png`() {
        assertTrue(SlackPoster.lookMissing(null, null))
        assertTrue(SlackPoster.lookMissing(null, ""))
        assertFalse(SlackPoster.lookMissing(null, "missing_scope"))
        assertFalse(SlackPoster.lookMissing(null, "service_unavailable"))
        assertFalse(SlackPoster.lookMissing(ByteArray(1), null))
        assertFalse(SlackPoster.lookMissing(ByteArray(1), ""))
    }

    @Test
    fun `thread gone is only Slack saying the message is not there`() {
        assertTrue(SlackPoster.threadGone("thread_not_found"))
        assertTrue(SlackPoster.threadGone("message_not_found"))
        assertFalse(SlackPoster.threadGone("missing_scope"))
        assertFalse(SlackPoster.threadGone("service_unavailable"))
        assertFalse(SlackPoster.threadGone(""))
    }

    @Test
    fun `a stored thread is enough — do not list the Slack channel`() {
        assertFalse(SlackPoster.shouldListChannel(listOf("1.1")))
        assertFalse(SlackPoster.shouldListChannel(listOf("", "2.2")))
        assertTrue(SlackPoster.shouldListChannel(emptyList()))
        assertTrue(SlackPoster.shouldListChannel(listOf("", "")))
    }

    @Test
    fun `the chapter post is missing only when Slack confirmed the txt is gone`() {
        assertTrue(SlackPoster.lookTopLevelMissing(null, null, false, true))
        assertTrue(SlackPoster.lookTopLevelMissing(null, "", false, true))
        assertFalse(SlackPoster.lookTopLevelMissing(null, null, true, true))
        assertFalse(SlackPoster.lookTopLevelMissing(null, null, false, false))
        assertFalse(SlackPoster.lookTopLevelMissing(null, "missing_scope", false, true))
        assertFalse(SlackPoster.lookTopLevelMissing(null, "service_unavailable", false, true))
        assertFalse(SlackPoster.lookTopLevelMissing(ByteArray(1), null, false, true))
        val gone = SlackPoster.Existing(
            png = null,
            threads = listOf("1.1"),
            txtSeen = false,
            knownThreadsGone = true,
        )
        assertTrue(SlackPoster.lookTopLevelMissing(gone))
        val stillThere = SlackPoster.Existing(
            png = null,
            threads = listOf("1.1"),
            txtSeen = true,
            knownThreadsGone = false,
        )
        assertFalse(SlackPoster.lookTopLevelMissing(stillThere))
        val neverPosted = SlackPoster.Existing(
            png = null,
            threads = emptyList(),
            txtSeen = false,
            knownThreadsGone = false,
        )
        assertFalse(SlackPoster.lookTopLevelMissing(neverPosted))
    }

    @Test
    fun `catalog txt seen is the file Slack still has not a remembered thread`() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val hist = listOf(
            SlackPoster.HistoryMsg("1.1", files = listOf(SlackPoster.NamedFile("$hash.txt"))),
        )
        val files = listOf(SlackPoster.NamedFile("$hash.txt", threadTs = "2.2"))
        assertTrue(SlackPoster.catalogHit(hist, emptyList(), hash).txtSeen)
        assertTrue(SlackPoster.catalogHit(emptyList(), files, hash).txtSeen)
        assertFalse(
            SlackPoster.catalogHit(
                emptyList(),
                emptyList(),
                hash,
                knownThreads = listOf("9.9"),
            ).txtSeen,
        )
        assertEquals(
            listOf("9.9"),
            SlackPoster.catalogHit(
                emptyList(),
                emptyList(),
                hash,
                knownThreads = listOf("9.9"),
            ).threads,
        )
    }

    @Test
    fun `only a refusal to read the channel counts as denied`() {
        assertTrue(SlackPoster.readDenied("missing_scope"))
        assertTrue(SlackPoster.readDenied("not_in_channel"))
        assertTrue(SlackPoster.readDenied("channel_not_found"))
        assertFalse(SlackPoster.readDenied("ratelimited"))
        assertFalse(SlackPoster.readDenied("thread_not_found"))
        assertFalse(SlackPoster.readDenied(""))
        assertTrue(SlackPoster.lookDenied(null, "not_in_channel"))
        assertFalse(SlackPoster.lookDenied(ByteArray(1), "not_in_channel"))
        assertFalse(SlackPoster.lookDenied(null, null))
    }

    @Test
    fun `the catalog finds a hash's files by name or title in catalog order`() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        fun file(name: String, title: String = "", ts: String = "") =
            SlackPoster.CatFile(name, title, ts, org.json.JSONObject())
        val files = listOf(
            file("other.png"),
            file("${hash.uppercase()}.TXT", ts = "1.1"),
            file("", title = "$hash.png"),
            file("$hash.png", title = "$hash.png"),
            file("$hash.txt", ts = "2.2"),
            file("${hash}x.png"),
        )
        val catalog = SlackPoster.Catalog(emptyList(), files)
        assertEquals(listOf(files[1], files[2], files[3], files[4]), catalog.filesFor(hash))
        assertEquals(listOf(files[1], files[2], files[3], files[4]), catalog.filesFor(hash.uppercase()))
        assertEquals(emptyList<SlackPoster.CatFile>(), catalog.filesFor("nothing"))
        /* The narrowed list answers exactly what the whole one does. */
        val all = files.map { SlackPoster.NamedFile(it.name, it.title, it.threadTs) }
        val some = catalog.filesFor(hash).map { SlackPoster.NamedFile(it.name, it.title, it.threadTs) }
        assertEquals(
            SlackPoster.catalogHit(emptyList(), all, hash),
            SlackPoster.catalogHit(emptyList(), some, hash),
        )
    }

    /* A catalog is cached for every poster for two minutes: an answer
       read from one loaded while a files.info call failed is partial,
       whichever poster reads it. */
    @Test
    fun `an answer read from an incomplete catalog is incomplete`() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val poster = SlackPoster("token", "channel")
        val short = SlackPoster.Catalog(emptyList(), emptyList(), complete = false)
        val whole = SlackPoster.Catalog(emptyList(), emptyList())
        assertFalse(poster.findExisting(hash, emptyList(), short).complete)
        assertTrue(poster.findExisting(hash, emptyList(), whole).complete)
    }

    /* A listed file Slack says is gone never comes back: counting it
       as a gap kept every answer from its catalog incomplete for ever. */
    @Test
    fun `only a failed file lookup that says nothing about the file leaves a gap`() {
        assertFalse(SlackPoster.fileInfoLeavesGap("file_not_found"))
        assertFalse(SlackPoster.fileInfoLeavesGap("file_deleted"))
        assertTrue(SlackPoster.fileInfoLeavesGap(null))
        assertTrue(SlackPoster.fileInfoLeavesGap("ratelimited"))
        assertTrue(SlackPoster.fileInfoLeavesGap("missing_scope"))
        assertTrue(SlackPoster.fileInfoLeavesGap("not_in_channel"))
        assertTrue(SlackPoster.fileInfoLeavesGap("internal_error"))
    }
}
