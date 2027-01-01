package dev.vtlinh.noveldownloader

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class SavedSettingsTest {

    private val app = mapOf<String, Any?>(
        "readerFontSize" to 18.3f,
        "statusCheckDays" to 3,
        "ttsPosAt:sky" to 1_790_000_000_000L,
        "ttsPos:sky" to "Chapter 4.txt|12",
        "englishOnly" to true,
        "garbageSlugs" to setOf("bad", "worse"),
        "apiKey" to "sk-ant-secret",
        "slackBotToken" to "xoxb-secret",
        "slackChannelId" to "C123",
        "tree" to "content://phone/tree/primary%3ANovels",
        "smallPicturesDone" to "content://phone/tree/primary%3ANovels",
        "somethingNew" to "content://phone/document/1",
        "libraryFileOwner" to "me",
        "downloadQueue" to "[]",
        "updateLogDevice" to "abc",
    )

    @Test
    fun `every kind of setting comes back as it was`() {
        val s = SavedSettings("me", mapOf("app" to SavedSettings.kept(app)))
        assertEquals(s, SavedSettings.parse(s.toJson()))
        assertEquals(18.3f, SavedSettings.parse(s.toJson()).prefs["app"]!!["readerFontSize"])
    }

    @Test
    fun `keys, and what is only true on this phone, stay out of the folder`() {
        assertEquals(
            setOf("readerFontSize", "statusCheckDays", "ttsPosAt:sky", "ttsPos:sky", "englishOnly", "garbageSlugs", "slackChannelId"),
            SavedSettings.kept(app).keys,
        )
        assertFalse(SavedSettings("me", mapOf("app" to SavedSettings.kept(app))).toJson().contains("secret"))
    }

    @Test
    fun `a new install takes everything the folder has`() {
        val saved = SavedSettings.kept(app)
        assertEquals(saved, SavedSettings.toStore("app", mapOf("statusCheckDays" to 0, "apiKey" to "mine"), saved))
    }

    @Test
    fun `a later reading place and a garbage mark made here are kept`() {
        val out = SavedSettings.toStore(
            "app",
            mapOf("ttsPosAt:sky" to 1_790_000_000_001L, "ttsPos:sky" to "Chapter 9.txt|0", "garbageSlugs" to setOf("mine")),
            SavedSettings.kept(app),
        )
        assertFalse("ttsPos:sky" in out || "ttsPosAt:sky" in out)
        assertEquals(setOf("bad", "worse", "mine"), out["garbageSlugs"])
        assertEquals(3, out["statusCheckDays"])
    }

    @Test
    fun `a file can't set a key or this phone's folder`() {
        assertEquals(emptyMap<String, Any>(), SavedSettings.toStore("app", emptyMap(), mapOf("apiKey" to "x", "tree" to "y")))
    }

    @Test
    fun `speech rules from both are kept`() {
        fun rules(vararg ids: String) = JSONArray(ids.map { JSONObject().put("id", it) }).toString()
        val out = SavedSettings.toStore("speechEdits", mapOf("user" to rules("a", "b")), mapOf("user" to rules("b", "c")))
        val all = JSONArray(out["user"] as String)
        assertEquals(listOf("b", "c", "a"), (0 until all.length()).map { all.getJSONObject(it).getString("id") })
        assertEquals(rules("a"), SavedSettings.toStore("speechEdits", mapOf("user" to rules("a")), mapOf("user" to "broken"))["user"])
    }

    @Test
    fun `a file cut short or from a later version is refused`() {
        val whole = SavedSettings("me", emptyMap()).toJson()
        assertThrows(JSONException::class.java) { SavedSettings.parse(whole.dropLast(5)) }
        assertThrows(SavedSettings.TooNew::class.java) { SavedSettings.parse("""{"format":99}""") }
    }
}
