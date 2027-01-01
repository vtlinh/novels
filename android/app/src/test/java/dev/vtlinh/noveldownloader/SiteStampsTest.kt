package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.sites.Novelfull
import dev.vtlinh.noveldownloader.sites.Readnovel
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/* Website names stamped into chapters. The first case is a saved chapter as
   its reader saw it, since the site no longer serves that stamp; the page
   cases are captured ones. */
class SiteStampsTest {

    private fun unchanged(line: String) = assertEquals(line, SiteStamps.strip(line))

    private fun saved(site: Site, path: String): String =
        Extractor.parseChapter(Jsoup.parse(Manifests.page(path)), "x", 1, site)

    private fun body(site: Site, path: String): String = SiteStamps.strip(saved(site, path))

    @Test
    fun `a stamp inside a paragraph goes and the paragraph stays`() {
        assertEquals(
            "caused their HP to decrease near zero. Ren pushed Isolde aside",
            SiteStamps.strip(
                "caused their HP to decrease near zero. pan,d a-n0vel,c-o-m Ren pushed Isolde aside",
            ),
        )
    }

    @Test
    fun `the same name goes however it is spelled`() {
        for (stamp in listOf(
            "pandanovelcom", "pandanovel.com", "PandaNovel", "panda-novel.c0m", "p a n d a-n.o.v.e.l.c.o.m",
            "pan(d)a n0vel . c-o-m", "раndа nоvеl", "pαndα noνel", "ｐａｎｄａｎｏｖｅｌ．ｃｏｍ", "pan\u200Bda\u200Bnovel",
            "p anda nOvel.cO,m", "panda novel.com", "panda nOvel",
        )) {
            assertEquals(stamp, "He ran. She hid.", SiteStamps.strip("He ran. $stamp She hid."))
        }
    }

    /* The stamp is respelled every time, so no list of examples covers it. */
    @Test
    fun `random spellings of the address all go`() {
        val random = kotlin.random.Random(1)
        var tried = 0
        repeat(20_000) {
            val stamp = "pandanovelcom".mapIndexed { i, c ->
                val shown = when (random.nextInt(6)) {
                    0 -> c.uppercaseChar()
                    1 -> mapOf('o' to '0', 'a' to '@', 'e' to '3')[c] ?: c
                    else -> c
                }
                val gap = if (i > 0 && random.nextInt(3) == 0) listOf(" ", ",", ".", "-", "_", ", ").random(random) else ""
                gap + shown
            }.joinToString("")
            /* "panda novel" and "com" with nothing disguised: could be words */
            if (Regex("(?i)panda[\\W_]+novel[\\W_]+com").matches(stamp) &&
                !stamp.contains(Regex("[a-z][A-Z]|novel\\.com"))
            ) return@repeat
            tried++
            assertEquals(stamp, "He ran. She hid.", SiteStamps.strip("He ran. $stamp She hid."))
        }
        assertTrue("only $tried tried", tried > 19_000)
    }

    /* What was left of one on screen was "ƥ ṇd - |·ƈ m": the other letters,
       hidden by the setting for foreign letters, are filled in here. */
    @Test
    fun `lookalike letters go, bars and unknown ones too`() {
        for (stamp in listOf(
            "ƥαṇdα -ηονε|·ƈοm", "ƥαṇdα -ηθνε|·ƈθm", "ƥαṇdα -ոօνε|·ƈօm", "ƥаṇdа - ɴоѵе|·ƈоm", "ρɑɳɗɑ ɳσʋɛɭ.ƈσɱ", "PⱯNDⱯ NOVE!.COM",
            "panda nove|",
        )) {
            assertEquals(stamp, "He ran. She hid.", SiteStamps.strip("He ran. $stamp She hid."))
        }
    }

    @Test
    fun `random lookalike letters all go`() {
        val drawn = mapOf(
            'p' to "рρƥṕᴘ", 'a' to "аαạɑᴀą", 'n' to "ηոɴṇɲп", 'd' to "ԁɗḍđᴅ", 'o' to "оοօσøọ",
            'v' to "νѵυʋṿ", 'e' to "еεɛęᴇ", 'l' to "ӏłɭ|ʟ", 'c' to "сϲƈçᴄ", 'm' to "мṃɱᴍ",
        )
        val random = kotlin.random.Random(2)
        repeat(20_000) {
            val stamp = "pandanovelcom".mapIndexed { i, c ->
                (if (i == 5) " -" else if (i == 10) "·" else "") +
                    if (random.nextBoolean()) drawn.getValue(c).random(random) else c
            }.joinToString("")
            assertEquals(stamp, "He ran. She hid.", SiteStamps.strip("He ran. $stamp She hid."))
        }
    }

    /* the first three as they were on screen: one straight after a quote, two
       on their own lines */
    @Test
    fun `a misspelled name goes when it is disguised as well`() {
        assertEquals("plunge into chaos.”", SiteStamps.strip("plunge into chaos.”ραпdαs `noνɐ| сom"))
        assertEquals("Only an idiot would say no to him.", SiteStamps.strip("Only an idiot would say no to him.\nƥαṇdαs ηθνε|·ƈθm"))
        assertEquals("“It’s your sister.”", SiteStamps.strip("“It’s your sister.”\nƥαṇdαsηθνε|"))
        for (stamp in listOf("pαndαs n0vel", "p@nd n0vel.com", "p@ndanove|", "pan,da a-n0vell,c-o-m", "nоvеls f1re.nеt")) {
            assertEquals(stamp, "He saw a man. Tom hid.", SiteStamps.strip("He saw a man. $stamp Tom hid."))
        }
    }

    @Test
    fun `random misspellings all go`() {
        val random = kotlin.random.Random(3)
        val drawn = mapOf('p' to "рρƥ", 'a' to "аα@", 'n' to "ηոɴ", 'd' to "ԁɗ", 'o' to "оο0", 'v' to "νѵ", 'e' to "еε3", 'l' to "ӏ1")
        repeat(20_000) {
            val name = StringBuilder("pandanovel")
            repeat(random.nextInt(1, 3)) {
                val at = random.nextInt(1, name.length)
                when (random.nextInt(3)) {
                    0 -> name.insert(at, 'a' + random.nextInt(26))
                    1 -> name.deleteCharAt(at)
                    else -> name[at] = 'a' + random.nextInt(26)
                }
            }
            val swapped = name.indices.filter { name[it] in drawn }.shuffled(random).take(4)
            val stamp = name.mapIndexed { i, c -> if (i in swapped) drawn.getValue(c).random(random) else c }
                .joinToString("") + listOf(".com", " сom", "·c0m").random(random)
            assertEquals(stamp, "He ran. She hid.", SiteStamps.strip("He ran. $stamp She hid."))
        }
    }

    @Test
    fun `a website not known by name goes when its address is disguised`() {
        assertEquals("He ran.", SiteStamps.strip("He ran. 𝐟𝐫𝐞𝐞webn𝐨vel.𝐜𝐨𝐦"))
        assertEquals("He ran. She hid.", SiteStamps.strip("He ran. b0xnovel.cоm She hid."))
    }

    /* the saved file is the only copy, so these must survive */
    @Test
    fun `ordinary words that spell a name stay`() {
        unchanged("She was writing a panda novel. Communities loved it.")
        unchanged("He finished the panda novel, commented on it, and slept.")
        unchanged("He put down the novel; next came the letter.")
        unchanged("He closed the novel—next to it lay a knife.")
        unchanged("She threw the novel, fire caught it at once.")
        unchanged("A Panda Novel, Commended by All")
        unchanged("The Novel Next Door")
        unchanged("A panda. Novel ideas came to him.")
        unchanged("The pandas' novel. Come and see it!")
        unchanged("Two panda-novels, coming soon")
        unchanged("The novel’s fire came—next, the novel’s text.")
        unchanged("Cuốn novel, nếu có cơm thì đọc.")
        unchanged("Ngồi bên bàn đá, nó về lo cơm nước.")
        unchanged("Phần đã nó về lo cơm. Pan đà nó vẽ lên cơm.")
        val vietnamese = "Đọc novel nét quá, nôvel nét nữa nhé."
        unchanged(vietnamese)
        unchanged(java.text.Normalizer.normalize(vietnamese, java.text.Normalizer.Form.NFD))
        unchanged("Hey! Novel—fire! Tom ran. “Novel-next!” The novel—next! He laughed.")
        unchanged("It was a panda-novel’s plot. She shut the novel’s—next to it lay a pen.")
        unchanged("Pandas, no veal. Com-pletely wrong!")
        unchanged("Selling the novel. Net profit: 100")
        unchanged("I posted it on Webnovel.com (chapter 12) in 2019.")
        unchanged("The .com boom made him rich.")
        unchanged("  two  spaces  stay . . . and so does pan-fried  food")
        unchanged("Cơm.")
        unchanged("...Cơm!")
        unchanged("“Cốm?”")
        unchanged("STR 12 | DEX 14 | A panda | Novel idea!")
        unchanged("Он читал новый роман, пока панда спала.")
        unchanged("熊猫小说网的读者都喜欢看这本书，没有人知道为什么会这样。")
        unchanged("Quyển tiểu thuyết này rất hay, 世界 привет.")
    }

    /* as it was on screen, its name nowhere on the page */
    @Test
    fun `a disguised ending without its name goes and the dialogue after it stays`() {
        val speech = "\"Meat? Meat? I haven't had one for years.\""
        for (ending in listOf(".cоm", ".ᴄom", ".𝐜𝐨𝐦", ".c0m", ".nеt")) {
            assertEquals(ending, "\"You brought food?\"\n$speech", SiteStamps.strip("\"You brought food?\"\n$ending $speech"))
        }
        assertEquals(speech, SiteStamps.strip(".cоm$speech"))
        assertEquals("He ran. She hid.", SiteStamps.strip("He ran. .cоm She hid."))
        unchanged("The .com boom made him rich, and .net and .org came later.")
        unchanged("He typed .Com and waited.")
        unchanged("Ăn .cơm đi.")
        unchanged("Wait. . . come here . . .")
    }

    @Test
    fun `quotes close up around a stamp`() {
        assertEquals("“Run!”", SiteStamps.strip("“pan,d a-n0vel,c-o-m Run!”"))
        assertEquals("“Run!”", SiteStamps.strip("“Run! pan,d a-n0vel,c-o-m”"))
    }

    @Test
    fun `a line that is only a stamp goes, a blank one stays`() {
        assertEquals("One\nTwo", SiteStamps.strip("One\npᴀɴᴅᴀ ɴ0ᴠᴇʟ\nTwo"))
        assertEquals("One\nTwo", SiteStamps.strip("One\n .ᴄᴏᴍ\nTwo"))
        assertEquals("One\n\nTwo", SiteStamps.strip("One\n\nTwo"))
    }

    /* the first as it was on screen, at the end of a chapter */
    @Test
    fun `a long word of letters and digits goes and the text around it stays`() {
        val code = "e735528c5abb1dfc077561311d11bd3b0bc03c0ffba8bf6abdb17b476776944502c" +
            "9c65acca09e5b829b01f126b741672653a598c4f2b7f1e070b66498ddbce6fa385b951a1f2dd3fd136cae88a68ab9"
        for (word in listOf(code, code.uppercase(), code.take(16), "aZ9kQ2mW7xR4tY1p")) {
            assertEquals(word, "One.\nTwo.", SiteStamps.strip("One.\n$word\nTwo."))
            assertEquals(word, "He ran. She hid.", SiteStamps.strip("He ran. $word She hid."))
            assertEquals(word, "He ran.", SiteStamps.strip("He ran.$word"))
        }
        assertEquals(listOf(5..164), SiteStamps.ranges("One.\n$code\nTwo."))
    }

    @Test
    fun `long words of a story stay`() {
        for (line in listOf(
            "Her responsibilities were incomprehensible. Nooooooooooooooooo!",
            "He typed e735528c5abb1df and waited.",
            "It cost 10000000000000000 gold.",
            "The 10000000000000000th step, 10000000000000000years ago.",
            "The buffalo became rehabilitated202 with flesh.",
            "A twenty-3-year-old-swordsman with an AK-47-and-a-half.",
            "See https://archive.org/details/canada1535presen17munr for more.",
            "See archive.org/details/canada1535presen17munr.",
            "Write to shadow1234567890123@mail.com or shadow1234567890123.com.",
            "他在2023年的时候终于来到了这座城市里面生活",
        )) unchanged(line)
    }

    @Test
    fun `captured pages lose their stamps`() {
        val panda = body(Novelfull, "novelfull/chapters/net-picking-up-girls-with-my-system__chapter-1.html")
        assertFalse(panda.contains("ɴ0ᴠᴇʟ") || panda.contains("ᴄᴏᴍ"))
        assertTrue(panda.contains("one too?”\nIt was a mark made of runes."))

        val next = body(Readnovel, page("novel1613-"))
        assertFalse(next.contains("𝕔𝚘𝔪"))
        assertTrue(next.lines().any { it.endsWith("planted in her by the organization.") })

        val fire = body(Readnovel, page("novel1584-"))
        assertFalse(fire.contains("ire.n") || fire.contains("highest quality"))
        assertTrue(fire.contains("creating a whirlwind around him.\nThe speed at which"))

        val eat = body(Readnovel, page("novel1579-"))
        assertFalse(eat.contains("ire.net") || eat.contains("highest quality"))
        assertTrue(eat.contains("“Let’s go find something to eat.”\n"))
    }

    /* the page can only show dimmed what the file still has */
    @Test
    fun `a downloaded chapter keeps its stamps`() {
        val file = saved(Novelfull, "novelfull/chapters/net-picking-up-girls-with-my-system__chapter-1.html")
        assertTrue(file.contains("pᴀɴᴅᴀ ɴ0ᴠᴇʟ"))
    }

    @Test
    fun `a page with only a stamp on it is not saved as a chapter`() {
        val page = Jsoup.parse(Manifests.page("novelfull/chapters/net-picking-up-girls-with-my-system__chapter-1.html"))
        page.select("#chapter-content").html("<p>pᴀɴᴅᴀ ɴ0ᴠᴇʟ</p>")
        assertThrows(RuntimeException::class.java) { Extractor.parseChapter(page, "x", 1, Novelfull) }
    }

    @Test
    fun `a heading with a stamp above it or on it is not saved twice`() {
        val path = "novelfull/chapters/net-picking-up-girls-with-my-system__chapter-1.html"
        for (stamp in listOf("<p>pᴀɴᴅᴀ ɴ0ᴠᴇʟ</p><p>Chapter 1</p>", "<p>pan,d a-n0vel,c-o-m Chapter 1</p>")) {
            val page = Jsoup.parse(Manifests.page(path))
            page.select("#chapter-content").prepend(stamp)
            val file = Extractor.parseChapter(page, "x", 1, Novelfull)
            assertEquals(1, file.lines().count { it.contains("Chapter 1") })
        }
    }

    @Test
    fun `a stamp in a heading does not make it another chapter`() {
        assertTrue(Extractor.sameHeading("Chapter 5: Oath pan,d a-n0vel,c-o-m", "Chapter 5: Oath p anda nOvel.cO,m"))
        assertFalse(Extractor.sameHeading("Chapter 5: Oath pan,d a-n0vel,c-o-m", "Chapter 5: War"))
    }

    @Test
    fun `ranges point at the stamps in the whole text`() {
        val text = "Chapter 1\nNear zero. pan,d a-n0vel,c-o-m Ren ran.\n\n .ᴄᴏᴍ\nIt was late. panda nove|.com."
        assertEquals(
            listOf("pan,d a-n0vel,c-o-m", " .ᴄᴏᴍ", "panda nove|.com."),
            SiteStamps.ranges(text).map { text.substring(it) },
        )
    }

    /* Every chapter page there is: nothing else is cut from any of them. The
       font size menu reads as one long word, and is no part of a chapter. */
    @Test
    fun `no other captured chapter is touched`() {
        val cut = Manifests.rows("chapters.tsv").map { it.split('\t')[1] }.filter { path ->
            val page = Jsoup.parse(Manifests.page(path)).body()
            page.select("script, style, select").remove()
            for (p in page.select("p")) p.appendText("\n").prependText("\n")
            val text = page.wholeText()
            val furniture = Regex("(?i)freewebnovel|novelfull")
            text.lines().any { !furniture.containsMatchIn(it) && SiteStamps.strip(it) != it }
        }.map { it.substringAfterLast('/').substringBefore('-') }.toSet()
        assertEquals(setOf("net", "novel1613", "novel1584", "novel1579"), cut)
    }

    private fun page(start: String) = Manifests.rows("chapters.tsv")
        .map { it.split('\t')[1] }.single { it.startsWith("readnovel/chapters/$start") }
}
