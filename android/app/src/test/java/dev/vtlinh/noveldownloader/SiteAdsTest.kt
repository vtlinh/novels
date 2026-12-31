package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SiteAdsTest {

    private fun unchanged(line: String) = assertEquals(line, SiteStamps.strip(line))

    /* the first as it was on screen, on a line of its own */
    @Test
    fun `a sentence sending the reader to another website goes whole`() {
        for (ad in listOf(
            "I think you should take a look at readnovelfull.me",
            "I think you should take a look at read\u200Bnovelfull.me.",
            "Visit freewebnovel.com for the best novel reading experience.",
            "Please read the latest chapters at https://www.lightnovelworld.com/novel/x-12.",
            "The latest novels are published on novelbin.net!",
            "This chapter is updated by novelbuddy.io",
            "Source: Webnovel.com",
            "Latest chapters: novelhall.com",
            "You can continue reading this story at novelhall.com.",
        )) {
            assertEquals(ad, "One.\nTwo.", SiteStamps.strip("One.\n$ad\nTwo."))
            assertEquals(ad, "He ran.", SiteStamps.strip("He ran. $ad"))
            assertEquals(ad, "He ran. She hid.", SiteStamps.strip("He ran. ${ad.trimEnd('.', '!')}. She hid."))
            assertEquals(ad, "“He ran.”", SiteStamps.strip("“He ran.”$ad"))
        }
        assertEquals("He ran. She hid.", SiteStamps.strip("He ran. You can read more on novelbin.net. She hid."))
        assertEquals("One.\nTwo.", SiteStamps.strip("One.\nFreewebnovel.Com\nTwo."))
    }

    @Test
    fun `a story that names a website stays`() {
        unchanged("I posted it on Webnovel.com (chapter 12) in 2019.")
        unchanged("He visited webnovel.com every night, and read until dawn.")
        unchanged("“You should take a look at readnovelfull.me,” she said.")
        unchanged("“It is late. You should take a look at readnovelfull.me. Good night.”")
        unchanged("\"Visit webnovel.com!\" he shouted.")
        unchanged("I think you should take a look at the novel. Me? I hated it.")
        unchanged("You should visit example.com and then go home.")
        unchanged("Read the novel.")
        unchanged("Read the novel.Me, I preferred the film.")
        for (line in listOf(
            "The novel was ranked first on Webnovel.com.",
            "Her next novel, Dark Tide, was serialised on novelhub.net.",
            "He uploaded the next chapter to Webnovel.com that night.",
            "She checked the latest chapters on Webnovel.com, then sighed.",
            "The story was posted on novelupdates.com in 2015 and the novel is still popular.",
            "For more than ten years, he had read every story on Webnovel.com.",
            "He said you should try webnovel.com. She laughed.",
            "[System: You can now read the novel on webnovel.com.]",
            "You should visit novelhall.com, he thought.",
            "you should visit novelhall.com,” she said.",
            "Read the novel at novelhall.com, said the old man.",
            "Support from novelhall.com came late.",
            "‘You should read it on webnovel.com,’ she said.",
            "‘It’s late. Visit webnovel.com. Good night.’",
            "'Hi. Visit novelhall.com.' She hid.",
            "「You should read it on webnovel.com」 she said.",
            "「It is late. Visit webnovel.com. Good night.」",
        )) unchanged(line)
    }

    @Test
    fun `a sentence that goes on after the address is never cut in two`() {
        for (line in listOf(
            "Visit novelbin.net and then go home.",
            "Visit novelbin.net for more, and enjoy it.",
            "You should try novelhub.com for reading today, she said.",
            "Enjoy the novel at novelhub.com while it lasts, she said.",
            "Look at novelhub.com in the window, said the clerk.",
            "The newest novels at novelnest.com were sold out.",
            "This novel is published on novelnest.com by the author's friend.",
            "Source novelties.co is a shop in the village.",
            "Go to novelhub.com for Mr. Smith's notes.",
            "Visit novelhub.com... she wanted to say more.",
            "Visit novelhub.com. and then she left the room.",
        )) unchanged(line)
    }

    @Test
    fun `an advert after speech that has ended goes`() {
        assertEquals("「Hi.」 He ran.", SiteStamps.strip("「Hi.」 He ran. Visit novelhall.com."))
        assertEquals("He ran.", SiteStamps.strip("He ran. Read Tiên Hiệp at novelhall.com."))
    }

    @Test
    fun `an advert glued to the next sentence takes nothing of it`() {
        assertEquals("She hid.", SiteStamps.strip("I think you should take a look at readnovelfull.me.She hid."))
        assertEquals("He ran away.", SiteStamps.strip("Visit novelbin.net for more.He ran away."))
        assertEquals("He ran away.", SiteStamps.strip("Read the latest chapters at https://www.lightnovelworld.com/novel/x-12.He ran away."))
    }

    @Test
    fun `a very long line is no trouble`() {
        for (piece in listOf("a.", "novel", "x novelbin.com ", "read a b c d e f g ", "Tom ran. Visit novelbin.com now. ", "Tom ran. Visit novelbin.com. ")) {
            val line = piece.repeat(60_000 / piece.length)
            val start = System.nanoTime()
            SiteAds.inLine(line)
            val ms = (System.nanoTime() - start) / 1_000_000
            assertTrue("$piece took $ms ms", ms < 3_000)
        }
    }
}
