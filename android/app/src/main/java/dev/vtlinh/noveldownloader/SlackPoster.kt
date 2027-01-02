package dev.vtlinh.noveldownloader

import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/* Posts one unzipped chapter to Slack as {sha256}.txt, then looks in that
   file's thread for {sha256}.png — ChatGPT replies there, not as a new
   top-level message. */
class SlackPoster(
    private val token: String,
    private val channelId: String,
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
           (fileInfoLeavesGap), while this answer was built, here or
           while loading the catalog it was read from.
           The answer then reads as an ordinary one with no picture or
           no description, and nothing says which file was cut short;
           a caller that records "Slack has answered" checks this. It
           belongs to the answer, not the poster: the catalog outlives
           the poster that loaded it, and one poster serves every novel
           of a pass. */
        val complete: Boolean = true,
    )
    /* Downloaded {hash}.png plus the Slack file's own description. */
    data class FoundPng(val bytes: ByteArray, val alt: String = "")
    data class NamedFile(
        val name: String,
        val title: String = "",
        val threadTs: String = "",
    )
    data class HistoryMsg(
        val ts: String,
        val threadTs: String = "",
        val files: List<NamedFile>,
    )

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
        fun fileMatchesHash(hash: String, name: String, title: String) =
            fileMatchesExt(hash, "png", name, title)

        /* The chapter upload is {hash}.txt. After a failed wait we
           find every copy of that file and walk each thread. */
        fun fileMatchesTxt(hash: String, name: String, title: String) =
            fileMatchesExt(hash, "txt", name, title)

        /* The thread of every {hash}.txt in the channel. History is the
           source of truth for "did we already post this hash":
           files.list missed Chapter 374's first {hash}.txt and the app
           posted the same bytes again. The message ts is the thread — do
           not wait on shares. */
        fun txtThreads(hist: Iterable<HistoryMsg>, files: Iterable<NamedFile>, hash: String): List<String> =
            (
                historyTxtThreads(hist, hash) +
                    files.filter { fileMatchesTxt(hash, it.name, it.title) }.map { it.threadTs }
                ).filter { it.isNotEmpty() }.distinct()

        fun historyTxtThreads(messages: Iterable<HistoryMsg>, hash: String): List<String> {
            val seen = linkedSetOf<String>()
            for (m in messages) {
                if (m.files.none { fileMatchesTxt(hash, it.name, it.title) }) continue
                val ts = m.threadTs.ifEmpty { m.ts }
                if (ts.isNotEmpty()) seen.add(ts)
            }
            return seen.toList()
        }

        fun historyMsgOf(m: JSONObject): HistoryMsg {
            val files = mutableListOf<JSONObject>()
            collectMessageFiles(m, files)
            return HistoryMsg(
                ts = m.optString("ts"),
                threadTs = m.optString("thread_ts"),
                files = files.map { NamedFile(it.optString("name"), it.optString("title")) },
            )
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

        fun fileMatchesExt(
            hash: String,
            ext: String,
            name: String,
            title: String,
        ): Boolean {
            val h = hash.lowercase()
            if (h.isEmpty() || ext.isEmpty()) return false
            val want = "$h.${ext.lowercase()}"
            return name.lowercase() == want || title.lowercase() == want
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

        /* files.list (and some message stubs) include name + url but
           omit alt_txt. Image description is on files.info. Skip a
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

        /* files.list carries shares when Slack has them. A miss is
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
           file never comes back, and counting it as a gap made every
           answer read from a catalog that listed it incomplete on
           every pass, so no caption look was ever spent. Anything
           else (a transport error, ratelimited, a denied read, any
           other code) says nothing about the file. */
        fun fileInfoLeavesGap(code: String?): Boolean = when (code) {
            "file_not_found", "file_deleted" -> false
            else -> true
        }

        /* Slack lists files newest first and a thread's replies oldest first.
           A chapter can have more than one picture there, when two runs of
           the task that makes them overlap. The app uses the oldest wherever
           it looks, so a later look finds the same picture, and its own
           description. Of files made in the same second, the one lower in
           Slack's list counts as older. */
        fun oldestFirst(listed: List<JSONObject>): List<JSONObject> =
            listed.asReversed().sortedBy { it.optLong("created") }

        fun threadGone(code: String): Boolean =
            code == "thread_not_found" || code == "message_not_found"

        /* One history + files.list is reused for every missing hash
           in a burst. A post makes it out of date so the wait sees new files. */
        private const val CATALOG_TTL_MS = 2L * 60_000L

        /* A reading out of date is added to: only what came since is asked
           for, as the whole channel is a lot of data to read before every picture.
           It is read whole again at times, for what was deleted since. */
        private const val WHOLE_MS = 12L * 60L * 60_000L

        /* How far back from the newest thing known to read again, for what
           Slack was slow to show, or a phone to share after uploading it. */
        private const val OVERLAP_S = 60L * 60L

        /* A message's name on Slack is the time it was posted. */
        fun secondsOf(ts: String): Long? = ts.substringBefore('.').toLongOrNull()

        private val catalogLock = Any()
        private var cached: Reading? = null

        /* Counts the posts. A reading begun before one and finished after
           it does not know that post, so it is not kept for others. */
        private var posts = 0

        private fun outdateCatalog() = synchronized(catalogLock) {
            cached = cached?.copy(at = 0L)
            posts++
        }
    }

    /* A reading of a channel, added to at `at` and read whole at `wholeAt`.
       The phone's clock can be set back, so a time still to come counts as
       long ago. */
    data class Reading(val channelId: String, val catalog: Catalog, val at: Long, val wholeAt: Long) {
        fun isFresh(now: Long, maxAgeMs: Long) = now - at in 0 until maxAgeMs

        /* Whether it is enough to ask for what came since. */
        fun canGrow(now: Long) =
            catalog.complete && catalog.readError == null && now - wholeAt in 0 until WHOLE_MS
    }

    class Catalog(
        val hist: List<HistoryMsg>,
        val files: List<CatFile>,
        val readError: String? = null,
        /* False when a files.info call failed, leaving a gap, while
           the catalog was loaded, so some file may be missing its
           name or link. Kept with the cached catalog: every answer
           read from it is incomplete. */
        val complete: Boolean = true,
    ) {
        /* Each file's lowercase name and title to its places in
           `files`, built once per catalog. A burst matches every
           missing chapter against the same catalog, and lowercasing
           every file's name for each of them made that a scan per
           chapter. */
        private val byName: Map<String, List<Int>> by lazy {
            val out = HashMap<String, MutableList<Int>>()
            files.forEachIndexed { i, f ->
                val name = f.name.lowercase()
                val title = f.title.lowercase()
                out.getOrPut(name) { mutableListOf() }.add(i)
                if (title != name) out.getOrPut(title) { mutableListOf() }.add(i)
            }
            out
        }

        /* In seconds by Slack's clock, as the phone's own can be wrong. null
           when there is none. */
        val newestPost: Long? get() = hist.mapNotNull { secondsOf(it.ts) }.maxOrNull()
        val newestFile: Long? get() = files.maxOfOrNull { it.file.optLong("created") }?.takeIf { it > 0L }

        /* A complete reading, with one of only what came later. */
        fun grownBy(later: Catalog) = Catalog(
            (later.hist + hist).distinctBy { it.ts },
            (later.files + files).distinctBy { f -> f.file.optString("id").ifEmpty { f } },
            later.readError,
            later.complete,
        )

        /* The files named or titled {hash}.png or {hash}.txt, in
           catalog order. */
        fun filesFor(hash: String): List<CatFile> {
            val h = hash.lowercase()
            val at = sortedSetOf<Int>()
            byName["$h.png"]?.let { at.addAll(it) }
            byName["$h.txt"]?.let { at.addAll(it) }
            return at.map { files[it] }
        }
    }

    class CatFile(
        val name: String,
        val title: String,
        val threadTs: String,
        val file: JSONObject,
    )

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
        val done = try {
            api(
                "files.completeUploadExternal",
                sentOnce(
                    JSONObject()
                        .put("files", files)
                        .put("channel_id", channelId)
                        .toString().toRequestBody(JSON),
                ),
            )
        } finally {
            /* On a failure too: when only the reply was lost, Slack has the
               chapter and the last reading of the channel does not say so.
               A second try within two minutes then posted it again, a
               picture paid for twice. */
            outdateCatalog()
        }
        /* completeUpload often omits shares — the thread ChatGPT replies
           in is then unknown. files.info is the second look for that
           share timestamp. */
        val ts = shareTs(done) ?: fileInfo(chapter.fileId)?.let { shareTs(it) }
        return Post(chapter.hash, ts)
    }

    /* Looks for {hash}.png until it is there, its thread is gone or the
       time is up, and returns the last look. ChatGPT replies in the
       .txt thread. The newest files in the channel stand in when Slack
       never said which thread that is. */
    fun waitForImage(hash: String, threads: Collection<String>, timeoutMs: Long): Existing {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val found = if (threads.isEmpty()) findNewest(hash) else findInThreads(hash, threads)
            if (found.png != null || found.threadsGone || System.currentTimeMillis() >= deadline) return found
            Thread.sleep(POLL_MS)
        }
    }

    private fun findNewest(hash: String): Existing {
        val got = pickImage(hash, oldestFirst(listedFiles(maxPages = 1)))
        return Existing(got?.bytes, emptyList(), alt = got?.alt.orEmpty())
    }

    /* A stored thread is enough: the channel is listed only for a chapter
       with none. Throws when Slack would not let the app read and no png
       turned up anyway. */
    fun findExisting(hash: String, threads: Collection<String>): Existing =
        if (threads.isNotEmpty()) findInThreads(hash, threads) else findInCatalog(hash, catalog())

    /* Whether the channel has this chapter by now: a reading kept from before
       does not show what another phone posted since. */
    fun findBeforeSharing(hash: String): Existing = findInCatalog(hash, catalog(maxAgeMs = 0L))

    /* Walk these threads only, oldest first, as far as the one holding the png. */
    private fun findInThreads(hash: String, threads: Collection<String>): Existing {
        var refused: ApiException? = null
        var complete = true
        var gone = 0
        for (ts in threads.sorted()) {
            try {
                val got = pickImage(hash, replies(ts)) { complete = false } ?: continue
                return Existing(got.bytes, threads.toList(), got.alt, complete = complete)
            } catch (e: ApiException) {
                log("Slack thread: ${describe(e.code)}")
                when {
                    threadGone(e.code) -> gone++
                    e.code == "missing_scope" -> refused = e
                    else -> throw e
                }
            }
        }
        refused?.let { throw it }
        return Existing(
            null, threads.toList(),
            threadsGone = threads.isNotEmpty() && gone == threads.size, complete = complete,
        )
    }

    /* The png if files.list names it, else the thread of every {hash}.txt
       in channel history and files.list. History first — files.list missed
       Chapter 374's first upload of the same hash. Threads are returned
       even when there is no png, so a miss does not post a second
       {hash}.txt. */
    fun findInCatalog(hash: String, catalog: Catalog): Existing {
        val candidates = catalog.filesFor(hash)
        val threads = txtThreads(catalog.hist, candidates.map { NamedFile(it.name, it.title, it.threadTs) }, hash)
        var complete = catalog.complete
        val pictures = candidates.filter { fileMatchesHash(hash, it.name, it.title) }.map { it.file }
        for (listed in oldestFirst(pictures)) {
            val full = withDescription(listed) { complete = false }
            download(full)?.let {
                return Existing(it, threads, fileAlt(full), complete = complete)
            }
        }
        val found = findInThreads(hash, threads)
        if (found.png == null) catalog.readError?.let { throw ApiException(it) }
        return found.copy(complete = complete && found.complete)
    }

    private fun catalog(maxAgeMs: Long = CATALOG_TTL_MS): Catalog {
        val now = System.currentTimeMillis()
        val (before, last) = synchronized(catalogLock) { posts to cached?.takeIf { it.channelId == channelId } }
        if (last != null && last.isFresh(now, maxAgeMs)) return last.catalog
        val known = last?.takeIf { it.canGrow(now) }
        val fresh = known?.catalog?.let { it.grownBy(loadCatalog(it)) } ?: loadCatalog()
        synchronized(catalogLock) {
            /* as old as its first page */
            if (posts == before) cached = Reading(channelId, fresh, at = now, wholeAt = known?.wholeAt ?: now)
        }
        return fresh
    }

    /* Only what came after `known`, when there is one. The channel's posts
       come last: they say whether another phone was first. */
    private fun loadCatalog(known: Catalog? = null): Catalog {
        var readError: String? = null
        fun remember(code: String) {
            if (readError == null && readDenied(code)) {
                readError = code
            }
        }
        val files = mutableListOf<CatFile>()
        var complete = true
        try {
            val listed = listedFiles(maxPages = 20, known?.newestFile?.minus(OVERLAP_S))
            for (stub in listed) {
                val file = hydrate(stub) { complete = false }
                val name = file.optString("name")
                val title = file.optString("title")
                val ts = shareTsOf(file).orEmpty()
                files.add(CatFile(name, title, ts, file))
            }
        } catch (e: ApiException) {
            log("Could not list Slack files: ${describe(e.code)}")
            remember(e.code)
            if (e.code != "missing_scope") throw e
        }
        val hist = channelHistory(known?.newestPost?.minus(OVERLAP_S))
        hist.error?.let { remember(it) }
        val msgs = hist.msgs.map { historyMsgOf(it) }
        if (known == null) log("Read the Slack channel — ${msgs.size} messages and ${files.size} files")
        return Catalog(msgs, files, readError, complete)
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
       while leaving name blank. Does not fetch alt_txt: files.list
       already has name+url, and catalog hydrate runs on every file. */
    private fun hydrate(file: JSONObject, failed: () -> Unit): JSONObject =
        if (file.optString("name").isNotEmpty() && fileUrl(file).isNotEmpty()) file
        else lookedUp(file, failed)

    /* files.list omits Image description (alt_txt). After we have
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

    /* The channel's files, newest first, 100 to a page. A look after the
       wait has to see older {hash}.txt posts, not only the last page.
       Do not filter types=images — Slack then misses some thread uploads.
       Each file carries its shares when Slack has them: asking files.info
       for every one is what rate-limited a 344-file channel. */
    private fun listedFiles(maxPages: Int, since: Long? = null): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var page = 1
        do {
            val json = api(
                "files.list",
                FormBody.Builder()
                    .add("channel", channelId)
                    .add("count", "100")
                    .add("page", page.toString())
                    .apply { if (since != null) add("ts_from", since.toString()) }
                    .build(),
            )
            addObjects(json.optJSONArray("files"), out)
            val pages = json.optJSONObject("paging")?.optInt("pages", 1) ?: 1
        } while (page++ < minOf(pages, maxPages))
        return out
    }

    /* Top-level channel messages, every one asked for: a post left out would
       be taken for none, and the chapter posted again. The png lives in the
       txt thread, so history is only used to find {hash}.txt and its ts. */
    private data class ChannelHist(val msgs: List<JSONObject>, val error: String? = null)

    private fun channelHistory(since: Long?): ChannelHist {
        val out = mutableListOf<JSONObject>()
        try {
            var cursor = ""
            while (true) {
                val body = FormBody.Builder()
                    .add("channel", channelId)
                    .add("limit", "200")
                if (cursor.isNotEmpty()) body.add("cursor", cursor)
                if (since != null) body.add("oldest", since.toString())
                val json = api("conversations.history", body.build())
                addObjects(json.optJSONArray("messages"), out)
                val next = json.optJSONObject("response_metadata")
                    ?.optString("next_cursor").orEmpty()
                if (next.isEmpty() || next == cursor) break
                cursor = next
            }
        } catch (e: ApiException) {
            log("Could not read Slack history after ${out.size} messages: ${describe(e.code)}")
            if (!readDenied(e.code) && e.code != "method_not_supported_for_channel_type") throw e
            return ChannelHist(out, e.code)
        }
        return ChannelHist(out)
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
                /* deleted since the channel was read */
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
