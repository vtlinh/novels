package dev.vtlinh.noveldownloader

import org.json.JSONArray
import org.json.JSONObject

/* The settings, ratings and reading places that are kept in the library
   folder, so that a new install can go on from a copy of it. LibraryFile does
   the reading and writing; what goes in, and what wins when it comes back, is
   decided here, with no Android in it.

   `owner` is the install that wrote the file. Another one's file has come in
   with a copied folder, and must be read before anything is written over it. */
data class SavedSettings(val owner: String, val prefs: Map<String, Map<String, Any>>) {

    fun toJson(): String {
        val files = JSONObject()
        for ((file, values) in prefs.toSortedMap()) {
            val o = JSONObject()
            for ((key, value) in values.toSortedMap()) o.put(key, JSONArray().put(typeOf(value)).put(plain(value)))
            files.put(file, o)
        }
        return JSONObject().put("format", FORMAT).put("owner", owner).put("prefs", files).toString()
    }

    /* Written by a later version of the app, in a way this one can't read. */
    class TooNew : Exception()

    companion object {
        private const val FORMAT = 1

        const val APP = "app"
        const val SPEECH = SpeechEdits.PREFS

        /* A key or token typed in here. The folder gets copied around, and
           anyone who has a copy could spend with it. A new secret goes on
           this list. */
        private val SECRETS = setOf("apiKey", "slackBotToken")

        /* What is only true on this phone: where its folder is, its app
           updates, and the work it is in the middle of. */
        private val THIS_PHONE = setOf(
            TREE_KEY, LibraryFile.OWNER_KEY, LibraryFile.OPENED_KEY, LibraryFile.HASH_KEY,
            LibraryFile.SIZE_KEY, LibraryFile.TAKEN_KEY, ChapterImages.LAST_READING_KEY,
            SmallPictures.DONE_KEY, "compressJobActive",
            DownloadService.QUEUE_KEY, DownloadAsk.WAITING_KEY,
            UpdateLog.SENT_KEY, UpdateLog.DEVICE_KEY,
            Updater.REJECTED_VERSION_KEY, Updater.AUTO_GAVE_UP_KEY, Updater.QUIET_REFUSED_KEY,
            Updater.PENDING_NAME_KEY, Updater.CACHED_VERSION_KEY,
        )

        /* What of one preferences file goes into the folder. A value holding
           a phone's own address for a file means nothing anywhere else. */
        fun kept(all: Map<String, Any?>): Map<String, Any> {
            val out = HashMap<String, Any>()
            for ((key, value) in all) {
                if (value == null || key in SECRETS || key in THIS_PHONE) continue
                if (value is String && "content://" in value) continue
                out[key] = value
            }
            return out
        }

        /* Throws when this is not a whole settings file. */
        fun parse(text: String): SavedSettings {
            val o = JSONObject(text)
            if (o.getInt("format") > FORMAT) throw TooNew()
            val files = o.getJSONObject("prefs")
            return SavedSettings(
                o.getString("owner"),
                files.keys().asSequence().associateWith { file ->
                    val values = files.getJSONObject(file)
                    values.keys().asSequence().associateWith { value(values.getJSONArray(it)) }
                },
            )
        }

        private fun typeOf(v: Any) = when (v) {
            is String -> "string"
            is Int -> "int"
            is Long -> "long"
            is Float -> "float"
            is Boolean -> "boolean"
            is Set<*> -> "set"
            else -> error("not a preference: $v")
        }

        private fun plain(v: Any): Any = when (v) {
            is Float -> v.toDouble()
            is Set<*> -> JSONArray(v.map { it.toString() }.sorted())
            else -> v
        }

        private fun value(a: JSONArray): Any = when (val type = a.getString(0)) {
            "string" -> a.getString(1)
            "int" -> a.getInt(1)
            "long" -> a.getLong(1)
            "float" -> a.getDouble(1).toFloat()
            "boolean" -> a.getBoolean(1)
            "set" -> a.getJSONArray(1).let { s -> (0 until s.length()).mapTo(HashSet()) { s.getString(it) } }
            else -> error("unknown type $type")
        }

        /* What to store when a folder's settings meet this phone's own. The
           folder's answer wins: picking the folder is asking for it. Three
           things are never given up for it: a later reading place, a novel
           marked as garbage here, and a speech rule added here. */
        fun toStore(file: String, local: Map<String, Any?>, saved: Map<String, Any>): Map<String, Any> {
            val out = HashMap(kept(saved))   // a file from elsewhere gets no say in what is this phone's
            if (file == SPEECH) {
                (out[SpeechEdits.USER_KEY] as? String)?.let { theirs ->
                    out[SpeechEdits.USER_KEY] = allRules(theirs, local[SpeechEdits.USER_KEY] as? String)
                }
                return out
            }
            for ((stamp, keys) in PLACES) {
                for (slug in saved.keys.filter { it.startsWith(stamp) }.map { it.removePrefix(stamp) }) {
                    val here = local[stamp + slug] as? Long ?: 0L
                    val there = saved[stamp + slug] as? Long ?: 0L
                    if (here > there) for (key in keys) out.remove(key + slug)
                }
            }
            val garbage = (local[Garbage.KEY] as? Set<*>).orEmpty().map { it.toString() }
            (out[Garbage.KEY] as? Set<*>)?.let { theirs -> out[Garbage.KEY] = theirs.map { it.toString() }.toSet() + garbage }
            return out
        }

        /* each reading place by the time it was made */
        private val PLACES = mapOf(
            ReadingSpot.TTS_POS_AT to listOf(ReadingSpot.TTS_POS, ReadingSpot.TTS_POS_AT, ReadingSpot.TTS_PARA_TEXT),
            ReadingSpot.LAST_CH_AT to listOf(ReadingSpot.LAST_CH, ReadingSpot.LAST_CH_AT),
        )

        /* a list that can't be read leaves the other as it is */
        private fun allRules(theirs: String, ours: String?): String {
            fun read(text: String): List<JSONObject>? = try {
                JSONArray(text).let { a -> List(a.length()) { a.getJSONObject(it) } }
            } catch (e: org.json.JSONException) { null }

            val mine = read(ours ?: "[]") ?: return theirs
            val all = read(theirs) ?: return ours ?: theirs
            val ids = all.mapTo(HashSet()) { it.optString("id") }
            return JSONArray(all + mine.filter { it.optString("id") !in ids }).toString()
        }
    }
}
