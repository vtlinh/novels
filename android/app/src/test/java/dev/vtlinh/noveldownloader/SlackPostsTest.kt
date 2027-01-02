package dev.vtlinh.noveldownloader

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlackPostsTest {
    private val one = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val two = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    private val empty = SlackPosts("C")

    private fun message(ts: String, name: String = "", title: String = "", thread: String = "") = JSONObject()
        .put("ts", ts).put("thread_ts", thread)
        .put("files", JSONArray().put(JSONObject().put("name", name).put("title", title)))

    private fun days(n: Long) = (1_000_000_000L + n * 86_400L).toString() + ".000100"

    @Test
    fun `a chapter is known by the name or title of its file, and nothing else is kept`() {
        val posts = empty.with(
            listOf(
                message("5.1", name = "holiday.png"),
                message("4.1", name = "${one}x.txt"),
                message("3.1", title = "$one.txt"),
                message("2.1", name = "${two.uppercase()}.TXT"),
            ),
        )
        assertEquals(setOf("3.1"), posts.threadsOf(one))
        assertEquals(setOf("2.1"), posts.threadsOf(two.uppercase()))
        assertEquals(5L, posts.newest)
        assertFalse(posts.encode().contains("holiday"))
    }

    @Test
    fun `a later reading is added, and a chapter posted twice has both threads`() {
        val posts = empty.with(listOf(message("2.1", "$one.txt"))).with(listOf(message("9.1", "$one.txt"), message("2.1", "$one.txt")))
        assertEquals(setOf("2.1", "9.1"), posts.threadsOf(one))
        assertEquals(9L, posts.newest)
        assertEquals(9L, posts.with(emptyList()).newest)
    }

    @Test
    fun `a picture in the channel counts for its chapter, and a reply for its thread`() {
        val posts = empty.with(listOf(message("7.1", "$one.png"), message("8.1", "$two.png", thread = "1.1")))
        assertEquals(setOf("7.1"), posts.threadsOf(one))
        assertEquals(setOf("1.1"), posts.threadsOf(two))
    }

    @Test
    fun `this phone's own post is added without counting as the newest read`() {
        val posts = empty.with(listOf(message("2.1", "$two.txt"))).with(one, "9.1")
        assertEquals(setOf("9.1"), posts.threadsOf(one))
        assertEquals(2L, posts.newest)
    }

    @Test
    fun `the first reading asks for everything, and a later one from an hour before the newest`() {
        assertNull(empty.readFrom)
        assertEquals(10_000L - 3600L, empty.with(listOf(message("10000.9"), message("9000.1"))).readFrom)
    }

    @Test
    fun `a reading is used again only while it is new, also when the clock was set back`() {
        assertTrue(SlackPoster.isFresh(readAt = 1000, now = 1009, maxAgeMs = 10))
        assertFalse(SlackPoster.isFresh(readAt = 1000, now = 1010, maxAgeMs = 10))
        assertFalse(SlackPoster.isFresh(readAt = 1000, now = 900, maxAgeMs = 10))
        /* the look right before sharing */
        assertFalse(SlackPoster.isFresh(readAt = 1000, now = 1000, maxAgeMs = 0))
    }

    @Test
    fun `a post is forgotten half a year later, by Slack's clock`() {
        val posts = empty.with(listOf(message(days(0), "$one.txt")))
        assertEquals(setOf(days(0)), posts.with(listOf(message(days(180), "$two.txt"))).threadsOf(one))
        val later = posts.with(listOf(message(days(181), "$two.txt")))
        assertEquals(emptySet<String>(), later.threadsOf(one))
        assertFalse(later.encode().contains(one))
        assertTrue(later.isOld(days(0)))
        assertFalse(empty.isOld(days(0)))
        /* longer than a chapter waits for its picture */
        assertTrue(SlackPosts.KEEP_S * 1000L > ChapterImages.ASK_AGAIN_MS + ChapterImages.HALF_READ_MS)
    }

    @Test
    fun `what was saved is read back the same, and anything else as nothing`() {
        val posts = empty.with(listOf(message("3.1", "$one.txt"), message("2.1", "$one.txt"), message("1.1", "$two.txt")))
        assertEquals(posts, SlackPosts.decode(posts.encode()))
        assertNull(SlackPosts.decode(""))
        assertNull(SlackPosts.decode("C\nsoon\n"))
        assertNull(SlackPosts.decode("C\n3\n$one\n"))
    }
}
