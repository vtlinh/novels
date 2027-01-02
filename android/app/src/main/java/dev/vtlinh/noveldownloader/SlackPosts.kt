package dev.vtlinh.noveldownloader

import org.json.JSONObject

/* Which chapters were posted to a Slack channel, and under which threads.
   Kept on the phone between readings of the channel: a new post always comes
   after the ones already read, so only what is newer is ever asked for.

   `newest` is the time of the newest message read, in seconds by Slack's
   clock, as the phone's own can be wrong. null before the first reading. */
data class SlackPosts(
    val channelId: String,
    val newest: Long? = null,
    private val threads: Map<String, Set<String>> = emptyMap(),
) {
    fun threadsOf(hash: String): Set<String> = threads[hash.lowercase()].orEmpty()

    /* With these channel messages added, and posts too old to keep dropped. */
    fun with(messages: List<JSONObject>): SlackPosts {
        val latest = (messages.mapNotNull { secondsOf(it.optString("ts")) } + listOfNotNull(newest)).maxOrNull()
        val all = HashMap(threads)
        for (message in messages) {
            val ts = threadOf(message)
            if (ts.isEmpty()) continue
            for (hash in hashesIn(message)) all[hash] = all[hash].orEmpty() + ts
        }
        return SlackPosts(channelId, latest, all).withoutOld()
    }

    fun with(hash: String, threadTs: String) =
        copy(threads = threads + (hash.lowercase() to threadsOf(hash) + threadTs))

    /* From when to ask for messages, to add to these. null for all of them. */
    val readFrom: Long? get() = newest?.minus(OVERLAP_S)

    /* Posted so long before the newest message that it is not kept. */
    fun isOld(ts: String): Boolean {
        val at = secondsOf(ts) ?: return false
        return newest != null && newest - at > KEEP_S
    }

    private fun withoutOld() =
        copy(threads = threads.mapValues { (_, all) -> all.filterNotTo(linkedSetOf(), ::isOld) }.filterValues { it.isNotEmpty() })

    fun encode(): String = buildString {
        append(channelId).append('\n').append(newest ?: "").append('\n')
        for ((hash, all) in threads) for (ts in all) append(hash).append(' ').append(ts).append('\n')
    }

    companion object {
        /* A forgotten post can be paid for again by a phone that has no record
           of its own, such as one that reaches the chapter months after the
           other. So this is much longer than a chapter waits for its picture
           (ChapterImages.ASK_AGAIN_MS). With a picture every half hour, the
           most posts there usually are, half a year is under 1 MB. */
        const val KEEP_S = 180L * 24L * 60L * 60L

        /* How far back from the newest message to read again, for a post Slack
           was slow to show. Nothing ever reads further back, so a post missed
           here would be paid for twice. An hour holds only a few posts. */
        const val OVERLAP_S = 60L * 60L

        /* A chapter is posted as {sha256}.txt. Its picture is {sha256}.png,
           a reply to that post unless someone put it in the channel itself. */
        private val CHAPTER_FILE = Regex("([0-9a-f]{64})\\.(?:txt|png)")

        /* null for anything this did not write. */
        fun decode(text: String): SlackPosts? {
            val lines = text.lines()
            val newest = lines.getOrNull(1)?.toLongOrNull() ?: return null
            val threads = HashMap<String, MutableSet<String>>()
            for (line in lines.drop(2)) {
                if (line.isEmpty()) continue
                val (hash, ts) = line.split(' ').takeIf { it.size == 2 } ?: return null
                threads.getOrPut(hash) { linkedSetOf() }.add(ts)
            }
            return SlackPosts(lines[0], newest, threads)
        }

        /* A message's name on Slack is the time it was posted. */
        fun secondsOf(ts: String): Long? = ts.substringBefore('.').toLongOrNull()

        private fun threadOf(message: JSONObject) = message.optString("thread_ts").ifEmpty { message.optString("ts") }

        private fun hashesIn(message: JSONObject): Set<String> {
            val files = mutableListOf<JSONObject>()
            SlackPoster.collectMessageFiles(message, files)
            return files.flatMap { listOf(it.optString("name"), it.optString("title")) }
                .mapNotNullTo(linkedSetOf()) { CHAPTER_FILE.matchEntire(it.lowercase())?.groupValues?.get(1) }
        }
    }
}
