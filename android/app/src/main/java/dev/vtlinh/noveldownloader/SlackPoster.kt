package dev.vtlinh.noveldownloader

import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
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
        val readError: String? = null,
        val alt: String = "",
        val txtSeen: Boolean = false,
        val knownThreadsGone: Boolean = false,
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
    data class CatalogHit(
        val pngName: String?,
        val threads: List<String>,
        val txtSeen: Boolean = false,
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

        /* Channel history is the source of truth for "did we already
           post this hash". files.list missed Chapter 374's first
           {hash}.txt and the app posted the same bytes again. The
           message ts is the thread — do not wait on shares. */
        /* One history + files.list answers every missing hash. */
        fun catalogHit(
            hist: Iterable<HistoryMsg>,
            files: Iterable<NamedFile>,
            hash: String,
            knownThreads: Collection<String> = emptyList(),
        ): CatalogHit {
            val threads = linkedSetOf<String>()
            for (ts in knownThreads) if (ts.isNotEmpty()) threads.add(ts)
            val histThreads = historyTxtThreads(hist, hash)
            for (ts in histThreads) threads.add(ts)
            var png: String? = null
            var fileTxt = false
            for (f in files) {
                if (png == null && fileMatchesHash(hash, f.name, f.title)) {
                    png = f.name.ifEmpty { f.title }
                }
                if (fileMatchesTxt(hash, f.name, f.title)) {
                    fileTxt = true
                    if (f.threadTs.isNotEmpty()) threads.add(f.threadTs)
                }
            }
            return CatalogHit(
                png,
                threads.toList(),
                txtSeen = histThreads.isNotEmpty() || fileTxt,
            )
        }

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
            addMessageFiles(m.optJSONArray("files"), out)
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
                addMessageFiles(a.optJSONArray("files"), out)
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

        private fun addMessageFiles(arr: JSONArray?, out: MutableList<JSONObject>) {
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

        /* History / files.list / replies all denied — waiting will not
           produce a png. A png we already downloaded wins. A 503 or
           network miss is not a deny. */
        fun lookDenied(png: ByteArray?, readError: String?): Boolean =
            png == null && readError != null && readDenied(readError)

        /* Slack refused to let the bot read the channel at all. */
        fun readDenied(code: String): Boolean = when (code) {
            "missing_scope", "not_in_channel", "channel_not_found" -> true
            else -> false
        }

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

        /* Slack answered and there is no png. Not a transport failure
           and not a permission deny — the 30-day give-up may stop. */
        fun lookMissing(png: ByteArray?, readError: String?): Boolean =
            png == null && readError.isNullOrEmpty()

        fun threadGone(code: String): Boolean =
            code == "thread_not_found" || code == "message_not_found"

        /* A stored Slack thread is enough — do not list the channel
           looking for a png we already asked for in that thread. */
        fun shouldListChannel(knownThreads: Collection<String>): Boolean =
            knownThreads.none { it.isNotEmpty() }

        /* The chapter post itself is gone: Slack answered, no png, no
           {hash}.txt in history or files.list, and every stored thread
           Slack was asked about came back as not there. A stored
           thread we never got to ask about is not a confirmation. */
        fun lookTopLevelMissing(
            png: ByteArray?,
            readError: String?,
            txtSeen: Boolean,
            knownThreadsGone: Boolean,
        ): Boolean = png == null &&
            readError.isNullOrEmpty() &&
            !txtSeen &&
            knownThreadsGone

        fun lookTopLevelMissing(found: Existing): Boolean = lookTopLevelMissing(
            found.png,
            found.readError,
            found.txtSeen,
            found.knownThreadsGone,
        )

        /* One history + files.list is reused for every missing hash
           in a burst. A post invalidates it so the wait sees new files. */
        const val CATALOG_TTL_MS = 2L * 60_000L
        private val catalogLock = Any()
        private var cachedChannel: String? = null
        private var cachedAt = 0L
        private var cached: Catalog? = null

        fun invalidateCatalog() {
            synchronized(catalogLock) {
                cached = null
                cachedChannel = null
                cachedAt = 0L
            }
        }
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

        /* The files named or titled {hash}.png or {hash}.txt, in
           catalog order: every file catalogHit or a png match could
           pick for this hash. */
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

    fun postChapter(text: String): Post {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val hash = Scenes.contentHash(text)
        val name = Scenes.slackFileName(text)
        val ticket = apiForm(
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
        val files = JSONArray().put(JSONObject().put("id", fileId).put("title", name))
        val done = apiJson(
            "files.completeUploadExternal",
            JSONObject()
                .put("files", files)
                .put("channel_id", channelId),
        )
        if (!done.optBoolean("ok", true)) {
            throw ApiException(done.optString("error", "unknown"))
        }
        /* completeUpload often omits shares — the thread ChatGPT replies
           in is then unknown. files.info is the second look for that
           share timestamp. */
        var ts = shareTs(done)
        if (ts.isNullOrEmpty()) ts = shareTs(fileInfo(fileId))
        invalidateCatalog()
        return Post(hash, ts)
    }

    /* ChatGPT replies in the .txt thread as {hash}.png. Walk that
       thread first. Replies often carry a file stub (id only); ask
       files.info for the name and download URL. files.list is the
       fallback when Slack omitted the share timestamp. */
    fun waitForImage(hash: String, threadTs: String?, timeoutMs: Long = MAX_WAIT_MS): FoundPng =
        waitForImage(hash, listOfNotNull(threadTs?.takeIf { it.isNotEmpty() }), timeoutMs)

    fun waitForImage(hash: String, threads: Collection<String>, timeoutMs: Long = MAX_WAIT_MS): FoundPng {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            findPng(hash, threads)?.let { return it }
            if (System.currentTimeMillis() >= deadline) {
                throw IOException("No image came back from Slack.")
            }
            Thread.sleep(POLL_MS)
        }
    }

    private fun findPng(hash: String, threadTs: String?): FoundPng? {
        if (!threadTs.isNullOrEmpty()) {
            try {
                return pickImage(hash, replies(threadTs))
            } catch (e: ApiException) {
                if (threadGone(e.code)) throw e
                if (e.code == "missing_scope") return null
                throw e
            }
        }
        try {
            return pickImage(hash, listedFiles())
        } catch (e: ApiException) {
            if (e.code == "missing_scope") return null
            throw e
        }
    }

    fun findExistingMany(
        wants: List<Pair<String, Collection<String>>>,
    ): Map<String, Existing> {
        if (wants.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, Existing>()
        var cat: Catalog? = null
        for ((hash, threads) in wants) {
            if (hash.isEmpty() || hash in out) continue
            val known = threads.filter { it.isNotEmpty() }
            out[hash] = if (!shouldListChannel(known)) {
                findInThreads(hash, known)
            } else {
                val loaded = cat ?: catalog().also { cat = it }
                findExisting(hash, threads, loaded)
            }
        }
        return out
    }

    /* Stored request threads, then every {hash}.txt in channel
       history, then files.list. History first — files.list missed
       Chapter 374's first upload of the same hash. Threads are
       returned even when the png cannot be downloaded, so a miss
       does not post a second {hash}.txt. */
    fun findExisting(hash: String, knownThreads: Collection<String> = emptyList()): Existing {
        val known = knownThreads.filter { it.isNotEmpty() }
        if (!shouldListChannel(known)) return findInThreads(hash, known)
        return findExisting(hash, known, catalog())
    }

    /* Walk only the stored threads. Slack saying the message is gone
       is how the chapter row drops that link — a miss is not. */
    fun findInThreads(hash: String, threads: Collection<String>): Existing {
        val known = threads.filter { it.isNotEmpty() }.toSet()
        var png: ByteArray? = null
        var alt = ""
        var readError: String? = null
        var txtSeen = false
        var complete = true
        val knownLive = mutableSetOf<String>()
        val knownGone = mutableSetOf<String>()
        for (ts in known) {
            try {
                val files = replies(ts)
                knownLive.add(ts)
                txtSeen = true
                if (png == null) {
                    val got = pickImage(hash, files) { complete = false }
                    if (got != null) {
                        png = got.bytes
                        alt = got.alt
                    }
                }
            } catch (e: ApiException) {
                log("Slack thread: ${describe(e.code)}")
                if (readError == null && readDenied(e.code)) {
                    readError = e.code
                }
                if (threadGone(e.code)) knownGone.add(ts)
                if (e.code != "missing_scope" && !threadGone(e.code)) {
                    throw e
                }
            }
        }
        val knownThreadsGone = known.isNotEmpty() &&
            knownLive.isEmpty() &&
            knownGone.containsAll(known)
        return Existing(png, known.toList(), readError, alt, txtSeen, knownThreadsGone, complete)
    }

    fun findExisting(
        hash: String,
        knownThreads: Collection<String>,
        catalog: Catalog,
    ): Existing {
        val candidates = catalog.filesFor(hash)
        val named = candidates.map { NamedFile(it.name, it.title, it.threadTs) }
        val hit = catalogHit(catalog.hist, named, hash, knownThreads)
        var png: ByteArray? = null
        var alt = ""
        var readError = catalog.readError
        var txtSeen = hit.txtSeen
        var complete = catalog.complete
        val known = knownThreads.filter { it.isNotEmpty() }.toSet()
        val knownLive = mutableSetOf<String>()
        val knownGone = mutableSetOf<String>()
        if (hit.pngName != null) {
            val file = candidates.firstOrNull {
                fileMatchesHash(hash, it.name, it.title)
            }
            if (file != null) {
                val full = withDescription(file.file) { complete = false }
                png = download(full)
                alt = fileAlt(full)
            }
        }
        if (png == null) {
            for (ts in hit.threads) {
                try {
                    val files = replies(ts)
                    if (ts in known) knownLive.add(ts)
                    txtSeen = true
                    val got = pickImage(hash, files) { complete = false }
                    if (got != null) {
                        png = got.bytes
                        alt = got.alt
                        break
                    }
                } catch (e: ApiException) {
                    log("Slack thread: ${describe(e.code)}")
                    if (readError == null && readDenied(e.code)) {
                        readError = e.code
                    }
                    if (threadGone(e.code) && ts in known) knownGone.add(ts)
                    if (e.code != "missing_scope" && !threadGone(e.code)) {
                        throw e
                    }
                }
            }
        }
        val knownThreadsGone = known.isNotEmpty() &&
            knownLive.isEmpty() &&
            knownGone.containsAll(known)
        return Existing(png, hit.threads, readError, alt, txtSeen, knownThreadsGone, complete)
    }

    fun catalog(): Catalog {
        val now = System.currentTimeMillis()
        synchronized(catalogLock) {
            val hit = cached
            if (hit != null && cachedChannel == channelId && now - cachedAt < CATALOG_TTL_MS) {
                return hit
            }
        }
        val fresh = loadCatalog()
        synchronized(catalogLock) {
            cachedChannel = channelId
            cachedAt = System.currentTimeMillis()
            cached = fresh
        }
        return fresh
    }

    private fun loadCatalog(): Catalog {
        var readError: String? = null
        fun remember(code: String) {
            if (readError == null && readDenied(code)) {
                readError = code
            }
        }
        val hist = channelHistory()
        hist.error?.let { remember(it) }
        val msgs = hist.msgs.map { historyMsgOf(it) }
        val files = mutableListOf<CatFile>()
        var complete = true
        try {
            val listed = listedFilesAll()
            for (stub in listed) {
                val file = hydrate(stub) { complete = false }
                val name = file.optString("name")
                val title = file.optString("title")
                val ts = threadTsOf(file).orEmpty()
                files.add(CatFile(name, title, ts, file))
            }
            log("Read the Slack channel — ${msgs.size} messages and ${files.size} files")
        } catch (e: ApiException) {
            log("Could not list Slack files: ${describe(e.code)}")
            remember(e.code)
            if (e.code != "missing_scope") throw e
        }
        return Catalog(msgs, files, readError, complete)
    }

    private fun findPng(hash: String, threads: Collection<String>): FoundPng? {
        val known = threads.filter { it.isNotEmpty() }
        if (known.isEmpty()) return findPng(hash, null as String?)
        var gone = 0
        for (ts in known) {
            try {
                findPng(hash, ts)?.let { return it }
            } catch (e: ApiException) {
                if (threadGone(e.code)) {
                    gone++
                    continue
                }
                throw e
            }
        }
        if (gone == known.size) throw ApiException("thread_not_found")
        return null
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
       already has name+url, and catalog hydrate runs on every file.
       A failed files.info answers `file` as it was, and calls `failed` if
       that leaves a gap (fileInfoLeavesGap). */
    private fun hydrate(file: JSONObject, failed: () -> Unit): JSONObject {
        val url = file.optString("url_private_download").ifEmpty {
            file.optString("url_private")
        }
        if (file.optString("name").isNotEmpty() && url.isNotEmpty()) return file
        val id = file.optString("id")
        if (id.isEmpty()) return file
        val info = fileInfoOrNull(id, failed) ?: return file
        return info.optJSONObject("file") ?: file
    }

    /* files.list omits Image description (alt_txt). After we have
       matched {hash}.png, ask files.info for that one file. A failed
       files.info answers `file` as it was, and calls `failed` if
       that leaves a gap (fileInfoLeavesGap). */
    private fun withDescription(file: JSONObject, failed: () -> Unit): JSONObject {
        if (!needsFileInfo(file)) return file
        val id = file.optString("id")
        val info = fileInfoOrNull(id, failed) ?: return file
        return info.optJSONObject("file") ?: file
    }

    private fun replies(threadTs: String): List<JSONObject> {
        val json = apiForm(
            "conversations.replies",
            FormBody.Builder()
                .add("channel", channelId)
                .add("ts", threadTs)
                .add("inclusive", "true")
                .add("limit", "50")
                .build(),
        )
        val out = mutableListOf<JSONObject>()
        val msgs = json.optJSONArray("messages") ?: return out
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            collectMessageFiles(m, out)
        }
        return out
    }

    /* Do not filter types=images — Slack then misses some thread uploads.
       Match {hash}.png after hydrate. */
    private fun listedFiles(): List<JSONObject> {
        val json = apiForm(
            "files.list",
            FormBody.Builder()
                .add("channel", channelId)
                .add("count", "50")
                .build(),
        )
        val out = mutableListOf<JSONObject>()
        addFiles(json.optJSONArray("files"), out)
        return out
    }

    /* Every file Slack will give us in this channel — a retry after
       give-up has to see older {hash}.txt posts, not only the last 50. */
    private fun listedFilesAll(): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var page = 1
        var pages = 1
        while (page <= pages && page <= 20) {
            val json = apiForm(
                "files.list",
                FormBody.Builder()
                    .add("channel", channelId)
                    .add("count", "100")
                    .add("page", page.toString())
                    .build(),
            )
            addFiles(json.optJSONArray("files"), out)
            pages = json.optJSONObject("paging")?.optInt("pages", 1) ?: 1
            if (pages < 1) break
            page++
        }
        return out
    }

    /* files.list already carries shares when Slack has them.
       Do not ask files.info for every listed file — that is what
       rate-limited a 344-file channel. History is the source of
       truth for {hash}.txt threads. */
    private fun threadTsOf(file: JSONObject): String? = shareTsOf(file)

    /* Top-level channel messages. The png lives in the txt thread,
       so history is only used to find {hash}.txt and its ts. */
    private data class ChannelHist(val msgs: List<JSONObject>, val error: String? = null)

    private fun channelHistory(): ChannelHist {
        val out = mutableListOf<JSONObject>()
        try {
            var cursor = ""
            var pages = 0
            while (pages < 10) {
                pages++
                val body = FormBody.Builder()
                    .add("channel", channelId)
                    .add("limit", "200")
                if (cursor.isNotEmpty()) body.add("cursor", cursor)
                val json = apiForm("conversations.history", body.build())
                val msgs = json.optJSONArray("messages") ?: JSONArray()
                for (i in 0 until msgs.length()) {
                    msgs.optJSONObject(i)?.let { out.add(it) }
                }
                val next = json.optJSONObject("response_metadata")
                    ?.optString("next_cursor").orEmpty()
                if (next.isEmpty()) break
                cursor = next
            }
        } catch (e: ApiException) {
            log("Could not read Slack history after ${out.size} messages: ${describe(e.code)}")
            if (e.code != "missing_scope" && e.code != "not_in_channel" &&
                e.code != "channel_not_found" &&
                e.code != "method_not_supported_for_channel_type"
            ) {
                throw e
            }
            return ChannelHist(out, e.code)
        }
        return ChannelHist(out)
    }

    private fun addFiles(arr: JSONArray?, out: MutableList<JSONObject>) {
        if (arr == null) return
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
    }

    private fun download(file: JSONObject): ByteArray? {
        val url = file.optString("url_private_download").ifEmpty {
            file.optString("url_private")
        }
        if (url.isEmpty()) {
            log("download ${file.optString("id")} ${file.optString("name")} no url")
            return null
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                log("download ${file.optString("name")} http ${r.code}")
                throw IOException("Could not download the Slack image (${r.code}).")
            }
            return r.body?.bytes() ?: throw IOException("Slack image was empty.")
        }
    }

    private fun fileInfo(fileId: String): JSONObject = fileInfoOrNull(fileId) ?: JSONObject()

    /* null when the call failed, which an empty answer cannot tell
       apart. `gap` hears of a failure that leaves a gap
       (fileInfoLeavesGap). */
    private fun fileInfoOrNull(fileId: String, gap: () -> Unit = {}): JSONObject? {
        return try {
            apiForm(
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
            apiForm(
                "conversations.join",
                FormBody.Builder().add("channel", channelId).build(),
            )
        } catch (e: ApiException) {
            if (!expectedJoinMiss(e.code)) throw e
        }
    }

    private fun apiForm(method: String, body: FormBody): JSONObject {
        val req = Request.Builder()
            .url("$API/$method")
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        return execute(req)
    }

    private fun apiJson(method: String, body: JSONObject): JSONObject {
        val req = Request.Builder()
            .url("$API/$method")
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return execute(req)
    }

    private fun execute(req: Request): JSONObject {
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
