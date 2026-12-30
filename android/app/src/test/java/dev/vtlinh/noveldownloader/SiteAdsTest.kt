package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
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
            "Source: Webnovel.com, updated by novlove.com",
        )) {
            assertEquals(ad, "One.\nTwo.", SiteStamps.strip("One.\n$ad\nTwo."))
            assertEquals(ad, "He ran.", SiteStamps.strip("He ran. $ad"))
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
    }
}
