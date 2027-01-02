package dev.vtlinh.noveldownloader

import android.util.AtomicFile
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/* Posts one unzipped chapter to Slack as {sha256}.txt, then looks in that
   file's thread for {sha256}.png — ChatGPT replies there, not as a new
   top-level message. */
class SlackPoster(
    private val token: String,
    private val channelId: String,
    private val postsFile: File,
) {

    class ApiException(val code: String) : IOException(describe(code))

    data class Post(val hash: String, val threadTs: String?)
    data class Existing(
        val png: ByteArray?,
        val threads: List<String>,
        val alt: String = "",
        /* Slack says every thread it was asked about is not there, so
           the chapter post itself is gone. */
        val threadsGone: Boolean = false,
        /* False when a files.info call failed, leaving a gap
           (fileInfoLeavesGap), while this answer was built.
           The answer then reads as an ordinary one with no picture or
           no description, and nothing says which file was cut short;
           a caller that records "Slack has answered" checks this. It
           belongs to the answer, not the poster: one poster serves
           every novel of a pass. */
        val complete: Boolean = true,
    )
    /* Downloaded {hash}.png plus the Slack file's own description. */
    data class FoundPng(val bytes: ByteArray, val alt: String = "")

    companion object {
        private const val API = "https://slack.com/api"
        private val TEXT = "text/plain; charset=utf-8".toMediaType()
        private val JSON = "application/json; charset=utf-8".toMediaType()
        const val POLL_MS = 10_000L
        const val MAX_WAIT_MS = 8L * 60_000L

        /* One client for every poster: a SlackPoster is made per
           request, and a client each threw away its connections and
           thread pool every time. Nothing here cancels all calls on
           the dispatcher. Not shared with Translator, whose cancel()
           does exactly that. */
        private val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .build()

        /* ChatGPT always saves as {hash}.png. A thread reply often
           returns a stub with only an id — hydrate, then match this. */
        fun fileMatchesHash(hash: String, name: String, title: String): Boolean {
            if (hash.isEmpty()) return false
            val want = "${hash.lowercase()}.png"
            return name.lowercase() == want || title.lowercase() == want
        }

        fun collectMessageFiles(m: JSONObject, out: MutableList<JSONObject>) {
            addObjects(m.optJSONArray("files"), out)
            m.optJSONObject("file")?.let { out.add(it) }
            val blocks = m.optJSONArray("blocks")
            if (blocks != null) {
                for (i in 0 until blocks.length()) {
                    val b = blocks.optJSONObject(i) ?: continue
                    /* Image blocks store the caption as alt_text, not
                       on the slim slack_file / file stub. */
                    val blockAlt = b.optString("alt_text")
                    b.optJSONObject("file")?.let { out.add(withBlockAlt(it, blockAlt)) }
                    b.optJSONObject("slack_file")?.let { out.add(withBlockAlt(it, blockAlt)) }
                    val id = b.optString("file_id")
                    if (id.isNotEmpty()) {
                        out.add(withBlockAlt(JSONObject().put("id", id), blockAlt))
                    }
                }
            }
            val atts = m.optJSONArray("attachments") ?: return
            for (i in 0 until atts.length()) {
                val a = atts.optJSONObject(i) ?: continue
                val attAlt = a.optString("alt_text")
                addObjects(a.optJSONArray("files"), out)
                a.optJSONObject("file")?.let { out.add(withBlockAlt(it, attAlt)) }
            }
        }

        /* Copy a Block Kit alt_text onto a file stub that has none. */
        fun blockAltToCopy(
            existingAltTxt: String,
            existingAltText: String,
            blockAlt: String,
        ): String {
            val t = blockAlt.trim()
            if (t.isEmpty()) return ""
            if (existingAltTxt.isNotEmpty() || existingAltText.isNotEmpty()) return ""
            return t
        }

        fun withBlockAlt(file: JSONObject, altText: String): JSONObject {
            val copied = blockAltToCopy(
                file.optString("alt_txt"),
                file.optString("alt_text"),
                altText,
            )
            if (copied.isEmpty()) return file
            return file.put("alt_text", copied)
        }

        private fun addObjects(arr: JSONArray?, out: MutableList<JSONObject>) {
            if (arr == null) return
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        }

        /* Slack's description of the picture: alt_txt first, then
           alt_text (Block Kit / upload spelling), then title. Skip a
           value that is only the filename — Slack copies that into
           both fields when ChatGPT left no caption (files.info
           example: alt_txt == "tedair.gif"). */
        fun fileAlt(altTxt: String, title: String, name: String): String {
            fun useful(raw: String): Boolean {
                val t = raw.trim()
                if (t.isEmpty()) return false
                val n = name.trim()
                if (n.isNotEmpty() && t.equals(n, ignoreCase = true)) return false
                val dot = t.lastIndexOf('.')
                if (dot > 0) {
                    val ext = t.substring(dot + 1).lowercase()
                    if (ext in setOf("png", "jpg", "jpeg", "gif", "webp")) {
                        val stem = t.substring(0, dot)
                        if (n.isNotEmpty() &&
                            stem.equals(n.substringBeforeLast('.', n), ignoreCase = true)
                        ) return false
                        /* {sha256}.png — 64 hex chars, the name we match on */
                        if (stem.length == 64 && stem.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                            return false
                        }
                    }
                }
                return true
            }
            val alt = altTxt.trim()
            if (useful(alt)) return alt
            val tit = title.trim()
            if (useful(tit)) return tit
            return ""
        }

        fun fileAlt(
            altTxt: String,
            altText: String,
            title: String,
            name: String,
        ): String = fileAlt(altTxt.ifEmpty { altText }, title, name)

        fun fileAlt(file: JSONObject): String = fileAlt(
            file.optString("alt_txt"),
            file.optString("alt_text"),
            file.optString("title"),
            file.optString("name"),
        )

        /* Message stubs can include name + url but omit
           alt_txt. Image description is on files.info. Skip a
           second look when the object already carried alt_txt /
           alt_text — even a filename placeholder. */
        fun needsFileInfo(id: String, alt: String, hasAltField: Boolean): Boolean {
            if (id.isEmpty()) return false
            if (alt.isNotEmpty()) return false
            if (hasAltField) return false
            return true
        }

        fun needsFileInfo(file: JSONObject): Boolean = needsFileInfo(
            file.optString("id"),
            fileAlt(file),
            file.has("alt_txt") || file.has("alt_text"),
        )

        fun describe(code: String): String = when (code) {
            "invalid_auth", "not_authed", "token_revoked", "account_inactive" ->
                "Slack rejected the bot token. Check it in Settings."
            "channel_not_found", "invalid_channel" ->
                "That Slack channel ID was not found."
            "not_in_channel" ->
                "Invite the bot to that public channel, or add the channels:join scope."
            "missing_scope" ->
                "The Slack app cannot read this channel. Add files:read and " +
                    "groups:history (private) or channels:history (public), " +
                    "reinstall the app, and paste the new token in Settings."
            "file_uploads_disabled" ->
                "This Slack workspace has file uploads turned off."
            else -> "Slack error: $code"
        }

        /* conversations.join only works on public channels. A private
           picture channel returns this; tryJoin treats it as fine and
           the upload continues. Keep the raw Slack code off Logs. */
        fun expectedJoinMiss(code: String): Boolean =
            code == "missing_scope" || code == "method_not_supported_for_channel_type"

        fun slackErrorLog(path: String, code: String): String? {
            val method = path.substringAfterLast('/')
            if (method == "conversations.join" && expectedJoinMiss(code)) return null
            if (code == "ratelimited") return null
            return "slack $path $code"
        }

        /* A file carries shares when Slack has them. A miss is
           not a reason to ask files.info — history already names
           each {hash}.txt thread. */
        fun shareTsOnChannel(f: JSONObject, channelId: String): String? {
            val shares = f.optJSONObject("shares") ?: return null
            for (kind in listOf("public", "private")) {
                val byChan = shares.optJSONObject(kind) ?: continue
                val arr = byChan.optJSONArray(channelId) ?: continue
                val ts = arr.optJSONObject(0)?.optString("ts").orEmpty()
                if (ts.isNotEmpty()) return ts
            }
            return null
        }

        /* Slack's Retry-After is seconds. Wait once or twice, then
           give up so a busy channel does not freeze the phone. */
        fun slackRetryWaitMs(
            code: String,
            httpCode: Int,
            retryAfter: String?,
            attempt: Int,
            maxAttempts: Int = 2,
        ): Long? {
            if (attempt >= maxAttempts) return null
            if (code != "ratelimited" && httpCode != 429) return null
            val sec = retryAfter?.toIntOrNull() ?: 10
            return sec.coerceIn(1, 30) * 1000L
        }

        /* Slack refused to let the bot read the channel at all: waiting
           will not produce a png. */
        fun readDenied(code: String): Boolean = when (code) {
            "missing_scope", "not_in_channel", "channel_not_found" -> true
            else -> false
        }

        fun readDenied(e: Exception): Boolean = e is ApiException && readDenied(e.code)

        /* Whether a failed files.info leaves a gap in the answer being
           built. `code` is the ApiException code, null for any other
           failure. Slack saying the file is gone is an answer: such a
           file never comes back, and counting it as a gap would make
           every answer from its thread incomplete, so no caption look
           would ever be spent. Anything
           else (a transport error, ratelimited, a denied read, any
           other code) says nothing about the file. */
        fun fileInfoLeavesGap(code: String?): Boolean = when (code) {
            "file_not_found", "file_deleted" -> false
            else -> true
        }

        fun threadGone(code: String): Boolean =
            code == "thread_not_found" || code == "message_not_found"

        /* Chapters looked up in a burst share one reading of the channel. */
        private const val READING_TTL_MS = 2L * 60_000L

        /* The phone's clock can be set back, so a time still to come is long ago. */
        fun isFresh(readAt: Long, now: Long, maxAgeMs: Long) = now - readAt in 0 until maxAgeMs

        /* Held while the channel is read, so two callers never read it at
           once. Guards everything below, and the file. */
        private val postsLock = Any()
        private var posts: SlackPosts? = null
        private var readAt = 0L
    }

    private fun log(msg: String) {
        DownloadService.appendLog("image: $msg")
    }

    /* A chapter sent to Slack that nobody sees there before it is shared. */
    class Upload(val hash: String, val name: String, val fileId: String)

    /* The slow half of posting a chapter, so that the last look for another
       phone's post can come between this and `share`. */
    fun upload(text: String): Upload {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val hash = Scenes.contentHash(text)
        val name = Scenes.slackFileName(text)
        val ticket = api(
            "files.getUploadURLExternal",
            FormBody.Builder()
                .add("filename", name)
                .add("length", bytes.size.toString())
                .build(),
        )
        val uploadUrl = ticket.optString("upload_url")
        val fileId = ticket.optString("file_id")
        if (uploadUrl.isEmpty() || fileId.isEmpty()) {
            throw IOException("Slack did not return an upload ticket.")
        }
        val put = Request.Builder()
            .url(uploadUrl)
            .post(bytes.toRequestBody(TEXT))
            .build()
        client.newCall(put).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Slack upload failed (${r.code}).")
        }
        tryJoin()
        return Upload(hash, name, fileId)
    }

    /* Puts the chapter in the channel. From here on it costs a picture. */
    fun share(chapter: Upload): Post {
        val files = JSONArray().put(JSONObject().put("id", chapter.fileId).put("title", chapter.name))
        var ts: String? = null
        try {
            val done = api(
                "files.completeUploadExternal",
                sentOnce(
                    JSONObject()
                        .put("files", files)
                        .put("channel_id", channelId)
                        .toString().toRequestBody(JSON),
                ),
            )
            /* completeUpload often omits shares — the thread ChatGPT replies
               in is then unknown. files.info is the second look for that
               share timestamp. */
            ts = shareTs(done) ?: fileInfo(chapter.fileId)?.let { shareTs(it) }
            return Post(chapter.hash, ts)
        } finally {
            /* When only the reply was lost, Slack has the chapter and the
               last reading of the channel does not say so. A second try
               within two minutes then posted it again, a picture paid for
               twice. */
            synchronized(postsLock) {
                val posted = ts
                if (posted == null) readAt = 0L else knownPosts()?.let { keep(it.with(chapter.hash, posted)) }
            }
        }
    }

    /* Looks for {hash}.png until it is there, its thread is gone or the
       time is up, and returns the last look. ChatGPT replies in the
       .txt thread. The channel is asked for it when Slack never said
       which thread that is. An older post of the chapter may be all it
       shows at first, so that one being gone ends nothing. */
    fun waitForImage(hash: String, threads: Collection<String>, timeoutMs: Long): Existing {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val found = if (threads.isNotEmpty()) findInThreads(hash, threads)
            else findInThreads(hash, readPosts(maxAgeMs = 0L).threadsOf(hash)).copy(threadsGone = false)
            if (found.png != null || found.threadsGone || System.currentTimeMillis() >= deadline) return found
            Thread.sleep(POLL_MS)
        }
    }

    /* A stored thread is enough: the channel is read only for a chapter
       with none. Threads are returned even when there is no png, so a miss
       does not post a second {hash}.txt. Throws when Slack would not let
       the app read. */
    fun findExisting(hash: String, threads: Collection<String>): Existing =
        findInThreads(hash, threads.ifEmpty { readPosts().threadsOf(hash) })

    /* Whether the channel has this chapter by now: a reading kept from before
       does not show what another phone posted since. */
    fun findBeforeSharing(hash: String): Existing = findInThreads(hash, readPosts(maxAgeMs = 0L).threadsOf(hash))

    /* Walk these threads only, oldest first, as far as the one holding the png. */
    private fun findInThreads(hash: String, threads: Collection<String>): Existing {
        var refused: ApiException? = null
        var complete = true
        val gone = mutableSetOf<String>()
        for (ts in threads.sorted()) {
            try {
                val got = pickImage(hash, replies(ts)) { complete = false } ?: continue
                return Existing(got.bytes, threads.toList(), got.alt, complete = complete)
            } catch (e: ApiException) {
                log("Slack thread: ${describe(e.code)}")
                when {
                    threadGone(e.code) -> gone += ts
                    e.code == "missing_scope" -> refused = e
                    else -> throw e
                }
            }
        }
        refused?.let { throw it }
        return Existing(
            null, threads - gone,
            threadsGone = threads.isNotEmpty() && gone.containsAll(threads), complete = complete,
        )
    }

    /* The chapters posted to the channel, from a reading at most `maxAgeMs`
       old. Slack is asked only for messages after the newest one known, also
       after the app was closed. */
    private fun readPosts(maxAgeMs: Long = READING_TTL_MS): SlackPosts = synchronized(postsLock) {
        val known = knownPosts()
        val now = System.currentTimeMillis()
        if (known != null && isFresh(readAt, now, maxAgeMs)) return known
        val read = readChannel(known ?: SlackPosts(channelId))
        keep(read)
        readAt = now
        return read
    }

    /* Under postsLock. null before this channel was first read. */
    private fun knownPosts(): SlackPosts? {
        posts?.takeIf { it.channelId == channelId }?.let { return it }
        readAt = 0L
        posts = try {
            SlackPosts.decode(AtomicFile(postsFile).readFully().toString(Charsets.UTF_8))?.takeIf { it.channelId == channelId }
        } catch (e: IOException) { null }
        return posts
    }

    /* Under postsLock. A file that cannot be written only means reading
       more of the channel the next time the app starts. */
    private fun keep(next: SlackPosts) {
        if (next == posts) return
        posts = next
        try {
            AtomicFile(postsFile).run {
                val out = startWrite()
                try {
                    out.write(next.encode().toByteArray())
                    finishWrite(out)
                } catch (e: IOException) {
                    failWrite(out)
                    throw e
                }
            }
        } catch (e: IOException) {
            log("Could not keep the list of Slack posts: ${e.message}")
        }
    }

    /* `known` with every top-level message after it, newest first. All of it or
       an exception: a post left out would be taken for none, and the chapter
       posted again. */
    private fun readChannel(known: SlackPosts): SlackPosts {
        var read = known
        var count = 0
        var cursor = ""
        while (true) {
            val body = FormBody.Builder()
                .add("channel", channelId)
                .add("limit", "200")
            if (cursor.isNotEmpty()) body.add("cursor", cursor)
            known.readFrom?.let { body.add("oldest", it.toString()) }
            val json = api("conversations.history", body.build())
            val messages = mutableListOf<JSONObject>()
            addObjects(json.optJSONArray("messages"), messages)
            read = read.with(messages)
            count += messages.size
            val next = json.optJSONObject("response_metadata")
                ?.optString("next_cursor").orEmpty()
            val pastKept = messages.lastOrNull()?.let { read.isOld(it.optString("ts")) } == true
            if (next.isEmpty() || next == cursor || pastKept) break
            cursor = next
        }
        if (known.newest == null) log("Read the Slack channel — $count messages")
        return read
    }

    /* `failed` hears of each files.info call that failed on the way
       and left a gap (fileInfoLeavesGap). */
    private fun pickImage(
        hash: String,
        files: List<JSONObject>,
        failed: () -> Unit = {},
    ): FoundPng? {
        val seen = mutableSetOf<String>()
        for (stub in files) {
            val id = stub.optString("id")
            if (id.isNotEmpty() && !seen.add(id)) continue
            val file = hydrate(stub, failed)
            val name = file.optString("name")
            val title = file.optString("title")
            if (!fileMatchesHash(hash, name, title)) {
                continue
            }
            val full = withDescription(file, failed)
            download(full)?.let { return FoundPng(it, fileAlt(full)) }
            log("pick $id $name download empty")
        }
        return null
    }

    /* Fill name / url_private when the list or reply only had an id.
       Title alone is not enough to skip — Slack often invents a caption
       while leaving name blank. Does not fetch alt_txt: this runs on
       every file of the thread. */
    private fun hydrate(file: JSONObject, failed: () -> Unit): JSONObject =
        if (file.optString("name").isNotEmpty() && fileUrl(file).isNotEmpty()) file
        else lookedUp(file, failed)

    /* Slack can omit Image description (alt_txt). After we have
       matched {hash}.png, ask files.info for that one file. */
    private fun withDescription(file: JSONObject, failed: () -> Unit): JSONObject =
        if (needsFileInfo(file)) lookedUp(file, failed) else file

    /* `file` as files.info has it. A failed call answers `file` as it was,
       and calls `failed` if that leaves a gap (fileInfoLeavesGap). */
    private fun lookedUp(file: JSONObject, failed: () -> Unit): JSONObject {
        val id = file.optString("id").ifEmpty { return file }
        return fileInfo(id, failed)?.optJSONObject("file") ?: file
    }

    private fun fileUrl(file: JSONObject): String =
        file.optString("url_private_download").ifEmpty { file.optString("url_private") }

    private fun replies(threadTs: String): List<JSONObject> {
        val json = api(
            "conversations.replies",
            FormBody.Builder()
                .add("channel", channelId)
                .add("ts", threadTs)
                .add("inclusive", "true")
                .add("limit", "50")
                .build(),
        )
        val messages = mutableListOf<JSONObject>()
        addObjects(json.optJSONArray("messages"), messages)
        return mutableListOf<JSONObject>().also { out -> messages.forEach { collectMessageFiles(it, out) } }
    }

    private fun download(file: JSONObject): ByteArray? {
        val url = fileUrl(file)
        if (url.isEmpty()) {
            log("download ${file.optString("id")} ${file.optString("name")} no url")
            return null
        }
        client.newCall(authorized(url).build()).execute().use { r ->
            if (!r.isSuccessful) {
                log("download ${file.optString("name")} http ${r.code}")
                /* deleted since its thread was read */
                if (r.code == 404 || r.code == 410) return null
                throw IOException("Could not download the Slack image (${r.code}).")
            }
            return r.body?.bytes() ?: throw IOException("Slack image was empty.")
        }
    }

    /* null when the call failed. `gap` hears of a failure that leaves a gap
       (fileInfoLeavesGap). */
    private fun fileInfo(fileId: String, gap: () -> Unit = {}): JSONObject? {
        return try {
            api(
                "files.info",
                FormBody.Builder().add("file", fileId).build(),
            )
        } catch (e: Exception) {
            val code = (e as? ApiException)?.code
            val why = code ?: e.message
            if (why != "ratelimited") log("files.info $fileId $why")
            if (fileInfoLeavesGap(code)) gap()
            null
        }
    }

    private fun shareTs(done: JSONObject): String? {
        done.optJSONObject("file")?.let { shareTsOf(it)?.let { ts -> return ts } }
        val files = done.optJSONArray("files") ?: return null
        val f = files.optJSONObject(0) ?: return null
        return shareTsOf(f)
    }

    private fun shareTsOf(f: JSONObject): String? = shareTsOnChannel(f, channelId)

    private fun tryJoin() {
        try {
            api(
                "conversations.join",
                FormBody.Builder().add("channel", channelId).build(),
            )
        } catch (e: ApiException) {
            if (!expectedJoinMiss(e.code)) throw e
        }
    }

    /* OkHttp sends a request again by itself when the connection breaks
       before the answer. For a post that could be a second one. */
    private fun sentOnce(body: RequestBody) = object : RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
        override fun isOneShot() = true
    }

    private fun authorized(url: String): Request.Builder =
        Request.Builder().url(url).header("Authorization", "Bearer $token")

    private fun api(method: String, body: RequestBody): JSONObject {
        val req = authorized("$API/$method").post(body).build()
        var attempt = 0
        while (true) {
            val wait = client.newCall(req).execute().use { r ->
                val text = r.body?.string() ?: ""
                val json = try {
                    JSONObject(text)
                } catch (e: Exception) {
                    if (r.code != 429) {
                        throw IOException("Slack returned a bad reply (${r.code}).")
                    }
                    JSONObject().put("ok", false).put("error", "ratelimited")
                }
                if (json.optBoolean("ok")) return json
                val code = json.optString("error", "http_${r.code}")
                slackRetryWaitMs(code, r.code, r.header("Retry-After"), attempt)
                    ?: run {
                        slackErrorLog(req.url.encodedPath, code)?.let { log(it) }
                        throw ApiException(code)
                    }
            }
            attempt++
            Thread.sleep(wait)
        }
    }
}
