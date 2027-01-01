package dev.vtlinh.noveldownloader

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/* Native Vietnamese->English translation via the Anthropic Message Batches API.
   No proxy is needed (native apps have no CORS). Chapters are translated in
   sequential bundles by one Opus request each; the request also returns new
   proper-name renderings, which carry forward in a glossary (stored in the app
   DB) so names stay consistent across the whole novel. Translated files go into
   a "translated/" subfolder with the same filenames, so re-runs skip what's
   done.

   Every submitted batch is recorded in the app DB before it is polled, so a
   batch orphaned by an app restart (or a Stop) is recovered on the next run
   instead of being paid for twice — Anthropic keeps batch results for 29 days. */
class Translator(
    private val context: Context,
    private val apiKey: String,
    private val log: (String) -> Unit,
    private val status: (String) -> Unit,
) {
    companion object {
        private const val OPUS = "claude-opus-5"
        private const val SONNET = "claude-sonnet-5"   // novel-title translation (short, cheap)
        private const val EFFORT = "medium"
        private const val MAX_TOKENS = 128000        // Opus 5 max output; a bundle's whole translation must fit under this
        private const val BUNDLE_TOKEN_BUDGET = 80000 // estimated output tokens packed per bundle (headroom below MAX_TOKENS)
        private const val MAX_RETRIES = 4
        private const val POLL_MS = 10_000L          // gap between batch status checks
        private const val RECOVER_MAX_TRIES = 5

        /* Vietnamese source ~2 chars/token; English output runs below this, so
           using it as the per-chapter output estimate over-counts (safe). */
        private fun estTokens(s: String) = (s.length + 1) / 2

        private val SYSTEM =
            "You are translating a Vietnamese web novel into natural, fluent English. You receive a bundle of consecutive chapters to translate TOGETHER as one continuous work — not as independent, isolated chapters — plus a glossary of proper-name renderings already fixed in earlier chapters.\n" +
                "Before writing any translation, read ALL the chapters in the bundle and decide one English rendering for every proper name that appears anywhere in them (reusing the glossary for names already in it). Then translate every chapter using that single shared set of renderings.\n" +
                "In your `chapters` output, `n` is the number from that chapter's `=== CHAPTER n ===` delimiter — its 1-based position in this bundle — NEVER the chapter number that appears inside the heading text.\n" +
                "Translation rules:\n" +
                "- Translate each labelled chapter into natural, fluent English, EVERYTHING it contains — including its first line, the chapter heading (e.g. \"Chương 5: Tiêu Viêm\" -> \"Chapter 5: Xiao Yan\"). Keep that heading as the translated chapter's first line, then the prose. Put each paragraph on its own line, separated by a SINGLE newline — never insert blank lines. Do not add or drop any heading, note, or commentary of your own — translate exactly what is given.\n" +
                "- NAME CONSISTENCY IS CRITICAL. Every proper name — characters, nicknames, places, sects/organizations, techniques, titles, brands — must use ONE identical English rendering in EVERY chapter it appears in across this bundle. If a name is in the glossary, reuse that rendering EXACTLY; for a name not in the glossary, commit to the single best rendering once and apply it identically everywhere in the bundle.\n" +
                "- Romanize person names in the conventional form for the name's likely origin: most are Sino-Vietnamese, so use the standard pinyin-style English rendering (e.g. \"Tiêu Viêm\" -> \"Xiao Yan\", \"Đấu Khí\" -> \"Dou Qi\"), not a diacritic-stripped copy. Translate meaningful place/organization/technique names.\n" +
                "Name-list rules (the `names` array):\n" +
                "- Return ONLY names that are NEW to the glossary — proper names that appear in these chapters but are NOT already listed in the glossary above. List each new name once, as a {vietnamese, english} pair whose english is exactly the rendering you used in the translation.\n" +
                "- Each pair is a NAME ONLY on both sides. The vietnamese value is the bare name exactly as written — a noun phrase, never a clause or sentence containing it. The english is the name as it appears in the translation, nothing else: no surrounding words, no parenthetical notes, and no \"/\" alternatives.\n" +
                "Return your result via the required structured JSON object: {\"chapters\":[{\"n\",\"text\"}],\"names\":[{\"vietnamese\",\"english\"}]}."

        private val BUNDLE_SCHEMA = JSONObject(
            """
            {"type":"object","properties":{
              "chapters":{"type":"array","items":{"type":"object","properties":{
                "n":{"type":"integer","description":"The number from this chapter's '=== CHAPTER n ===' delimiter — its 1-based position in the bundle. NEVER the chapter number in the heading text."},
                "text":{"type":"string","description":"This chapter's complete English translation."}
              },"required":["n","text"],"additionalProperties":false}},
              "names":{"type":"array","items":{"type":"object","properties":{
                "vietnamese":{"type":"string"},"english":{"type":"string"}
              },"required":["vietnamese","english"],"additionalProperties":false}}
            },"required":["chapters","names"],"additionalProperties":false}
            """.trimIndent(),
        )
    }

    private val store = DownloadStore.of(context)

    private val client = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.MINUTES)
        .build()

    private class ApiException(val code: Int, body: String) :
        Exception("Claude API $code: ${body.take(300)}")

    private class StoppedException : Exception()

    /* Set while a batch-create POST is on the wire. Creating a batch is the
       one call whose outcome we cannot re-derive: if the server took it and we
       never read the id, that bundle is billed in full and no record exists
       for recovery to find. */
    @Volatile private var creating = false

    /* Abort an in-flight request so Stop doesn't wait it out — except a create.
       Stop used to kill that too, so stopping during the seconds a large
       bundle spends uploading orphaned a paid batch outright. Everything else
       here is a read, or a cancel that the server will honour anyway. */
    fun cancel() {
        if (creating) return
        try { client.dispatcher.cancelAll() } catch (e: Exception) {}
    }

    /* ---- raw HTTP with retry/backoff ----
       `ignoreStop` marks the post-Stop calls (batch cancel, results collection)
       that must complete to keep paid-for work — they never abort early. */
    private suspend fun call(
        method: String,
        path: String,
        body: JSONObject?,
        isStopped: () -> Boolean,
        ignoreStop: Boolean = false,
        /* A dropped connection tells us nothing about whether the server acted.
           That's fine to retry for a read, but re-sending a batch CREATE bills
           the whole bundle again for a batch we'll never hold an id for. */
        retryOnDrop: Boolean = true,
    ): String {
        var lastErr: Exception? = null
        for (i in 0 until MAX_RETRIES) {
            if (!ignoreStop && isStopped()) throw StoppedException()
            try {
                val rb = if (method == "POST") {
                    (body?.toString() ?: "{}").toRequestBody("application/json".toMediaType())
                } else {
                    null
                }
                val req = Request.Builder()
                    .url("https://api.anthropic.com$path")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", "2023-06-01")
                    .header("content-type", "application/json")
                    .method(method, rb)
                    .build()
                client.newCall(req).execute().use { r ->
                    val text = r.body?.string() ?: ""
                    if (r.isSuccessful) return text
                    if (r.code != 429 && r.code < 500) throw ApiException(r.code, text) // client error — don't retry
                    /* A 5xx from a gateway is exactly as ambiguous as a dropped
                       socket: the backend may already have taken the batch.
                       Retrying a create then bills the whole bundle again for
                       something we will never hold an id for. 429 is safe —
                       nothing was accepted — so it still retries. */
                    if (!retryOnDrop && r.code != 429) throw ApiException(r.code, text)
                    lastErr = ApiException(r.code, text)
                }
            } catch (e: ApiException) {
                throw e
            } catch (e: IOException) {
                if (!ignoreStop && isStopped()) throw StoppedException()
                if (!retryOnDrop) throw e
                lastErr = e
            }
            pause(1000L shl i, isStopped, ignoreStop)
        }
        throw lastErr ?: IOException("request failed")
    }

    /* in short steps, so a Stop is noticed at once */
    private suspend fun pause(ms: Long, isStopped: () -> Boolean, ignoreStop: Boolean = false) {
        var slept = 0L
        while (slept < ms) {
            if (!ignoreStop && isStopped()) return
            delay(minOf(500L, ms - slept))
            slept += 500L
        }
    }

    /* What a failed request says about the batch it was asking after. An
       IOException counts as the network failing, which holds inside recovery
       because the only IOExceptions thrown there come from `call`: writing a
       recovered chapter reports failure through writeTranslated's return
       value (it catches everything), never by throwing, so a write that fails
       still takes the counted path. */
    private fun verdictOf(e: Exception): Translations.RecoveryVerdict = when (e) {
        is ApiException -> Translations.recoveryVerdict(e.code, transport = false)
        is IOException -> Translations.recoveryVerdict(null, transport = true)
        else -> Translations.recoveryVerdict(null, transport = false)
    }

    /* The status check of a batch being waited on. A batch takes minutes to
       hours and `call` gives up after about fifteen seconds, so a tunnel or a
       Wi-Fi handover during the wait used to end the whole run as failed —
       the record survived, but the user had to notice and start again. A
       failure that says nothing about the batch (offline, rate limit, server
       trouble) is waited out to the next poll instead, logged once per run of
       failures rather than every ten seconds. Once Stop is pressed it
       propagates as it always did, so a dead network cannot hold Stop open.
       A sign-in failure (401/403) is not waited out even though the record
       keeps it: nothing fixes a mistyped or revoked key by waiting, and
       waiting it out turned the API's immediate message into a poll that
       asked every ten seconds until the user pressed Stop. */
    private inner class StatusPoll(private val id: String, private val label: String) {
        private var failing = false

        /* Has it finished? A check that failed says no, and the wait goes on. */
        suspend fun ended(isStopped: () -> Boolean): Boolean {
            val text = try {
                call("GET", "/v1/messages/batches/$id", null, isStopped, ignoreStop = true)
            } catch (e: Exception) {
                val wait = when (e) {
                    is ApiException -> Translations.worthWaitingOut(e.code, transport = false)
                    else -> Translations.worthWaitingOut(null, transport = e is IOException)
                }
                if (isStopped() || !wait) throw e
                if (!failing) log("[$label] could not check on the batch (${e.message}); still waiting")
                failing = true
                return false
            }
            failing = false
            val batch = JSONObject(text)
            batch.optJSONObject("request_counts")?.let { c ->
                status("[$label] processing: ${c.optInt("processing")}  ok: ${c.optInt("succeeded")}  err: ${c.optInt("errored")}")
            }
            return batch.optString("processing_status") == "ended"
        }
    }

    /* Wait for a batch whose record is already on disk. Stop leaves at once:
       the next run picks the batch up where this one left it. */
    private suspend fun awaitEnd(id: String, label: String, isStopped: () -> Boolean) {
        val poll = StatusPoll(id, label)
        while (true) {
            if (isStopped()) throw StoppedException()
            if (poll.ended(isStopped)) return
            pause(POLL_MS, isStopped)
        }
    }

    /* Submit a batch and return its id, for the caller to record at once.

       Not retried on a dropped connection. Creating a batch is not idempotent
       and the API offers no idempotency key, so a response lost after the
       server accepted it would be re-sent as a SECOND paid batch that nothing
       ever polls. One orphan is bad; three is worse.

       Not sent once the service is being shut down: that cancels the run
       without a Stop, and nothing else between two bundles would notice
       before the next one was paid for. */
    private suspend fun createBatch(requests: JSONArray, isStopped: () -> Boolean): String = try {
        currentCoroutineContext().ensureActive()
        creating = true
        val body = JSONObject().put("requests", requests)
        JSONObject(call("POST", "/v1/messages/batches", body, isStopped, retryOnDrop = false)).getString("id")
    } finally { creating = false }

    /* ---- Message Batches ----
       Submit a batch, record it for recovery, poll until it ends, then fetch
       results keyed by custom_id. On Stop the batch is canceled server-side and
       whatever finished first is still collected. Returns custom_id -> message. */
    private suspend fun runBatch(
        requests: JSONArray,
        label: String,
        folder: String,
        slug: String,
        files: List<String>,
        urls: List<String>,
        isStopped: () -> Boolean,
    ): BatchRun {
        if (isStopped()) throw StoppedException()
        val id = createBatch(requests, isStopped)
        store.addPending(folder, slug, id, files, urls, System.currentTimeMillis())
        log("[$label] batch submitted (${requests.length()} request(s)); polling…")

        var cancelSent = false
        var cancelFailed = false
        val poll = StatusPoll(id, label)
        while (true) {
            if (isStopped() && !cancelSent && !cancelFailed) {
                try {
                    call("POST", "/v1/messages/batches/$id/cancel", JSONObject(), isStopped, ignoreStop = true)
                    /* set only once it actually went. Marking it sent before
                       the call meant a cancel the API refused was never tried
                       again — and this loop's only other exit is the batch
                       ending on its own. */
                    cancelSent = true
                    log("[$label] batch canceled — keeping results that already finished")
                } catch (e: Exception) {
                    cancelFailed = true
                    log("[$label] cancel failed — ${e.message}")
                }
            }
            if (poll.ended(isStopped)) break
            /* Stop has to be able to leave this. A cancel the API refuses
               leaves the batch running to completion while this polls for as
               long as that takes, pinning a foreground service with Stop
               apparently dead. A cancel that WENT is worth waiting out — the
               batch ends in moments and the results are already paid for —
               but a refused one is not: the record is on disk, so walking
               away costs nothing and the next run recovers it. */
            if (isStopped() && cancelFailed) throw StoppedException()
            /* cut short by Stop, whose cancel is worth sending at once */
            if (cancelSent) pause(2000L, isStopped, ignoreStop = true) else pause(POLL_MS, isStopped)
        }

        /* The record is NOT retired here. Fetching the results is not the
           same as having them on disk: a crash between the two would lose a
           batch we have already paid for, with nothing left to recover it
           from. The caller drops it once the chapters are written. */
        return BatchRun(id, fetchResults(id, label, isStopped))
    }

    /* a submitted batch's id alongside its results, so the record can be
       retired at the right moment rather than the convenient one */
    private class BatchRun(val id: String, val results: Map<String, JSONObject>)

    private suspend fun fetchResults(
        id: String,
        label: String,
        isStopped: () -> Boolean,
    ): Map<String, JSONObject> {
        val out = HashMap<String, JSONObject>()
        val text = call("GET", "/v1/messages/batches/$id/results", null, isStopped, ignoreStop = true)
        for (line in text.split("\n")) {
            if (line.isBlank()) continue
            val item = try { JSONObject(line) } catch (e: Exception) { continue }
            val cid = item.optString("custom_id")
            val result = item.optJSONObject("result") ?: continue
            val type = result.optString("type")
            if (type == "succeeded") {
                result.optJSONObject("message")?.let { out[cid] = it }
            } else if (!(type == "canceled" && isStopped())) {
                log("[$label] $cid: $type")
            }
        }
        return out
    }

    /* concatenated text of a message's content blocks */
    private fun messageText(msg: JSONObject): String {
        val content = msg.optJSONArray("content") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val b = content.optJSONObject(i) ?: continue
            if (b.optString("type") == "text") sb.append(b.optString("text"))
        }
        return sb.toString().trim()
    }

    private fun parseBundle(raw: String): JSONObject? = try {
        JSONObject(raw)
    } catch (e: Exception) {
        try {
            JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1))
        } catch (e2: Exception) {
            null
        }
    }

    private fun readText(uri: String): String? = try {
        context.contentResolver.openInputStream(Uri.parse(uri))?.use {
            Zips.unpacked(it.readBytes()).toString(Charsets.UTF_8)
        }
    } catch (e: Exception) { null }

    /* Never half a file under the real name: a short one left by a kill
       mid-write is a translation the next run never re-sends — English
       truncated for good, at the API's price. */
    private fun writeTranslated(tdir: Uri, name: String, text: String): Boolean = try {
        val body = Extractor.singleNewlines(Extractor.cleanEncoding(text))
        Zips.writeText(context.contentResolver, tdir, name, body, Compression.enabled(context))
        true
    } catch (e: Exception) { false }

    /* What filing a reply came to. `unsaved` is the chapters it held that are
       not on disk; `writeFailed` is those of them only the disk refused,
       which another run can still save. */
    private class Filed(val saved: Int, val unsaved: Set<String>, val writeFailed: Int)

    /* Save a reply's names and chapters, for a batch just collected and for
       one recovered alike: a mapping refused by the first must not be written
       by the second one run later. Null when the reply cannot be read.

       `n` is a bare index into what we submitted, and the prompt has to tell
       the model three times not to answer with the chapter number printed in
       the heading. When it does anyway, every entry lands one or more slots
       out — each chapter's English written under a neighbour's filename, which
       the reader joins by name alone and the translator never re-sends because
       the name exists. Both halves carry the chapter's number in their first
       line; if they disagree, the mapping is not to be trusted. */
    private fun fileReply(
        msg: JSONObject,
        tdir: Uri,
        folder: String,
        slug: String,
        glossary: LinkedHashMap<String, String>,
        done: HashSet<String>,
        label: String,
        nameAt: (Int) -> String?,
        sourceNumber: (Int) -> Int?,
    ): Filed? {
        val parsed = parseBundle(messageText(msg)) ?: return null
        mergeNames(parsed, glossary, folder, slug)
        val chapters = parsed.optJSONArray("chapters") ?: JSONArray()
        var saved = 0
        var writeFailed = 0
        val unsaved = HashSet<String>()
        for (i in 0 until chapters.length()) {
            val o = chapters.optJSONObject(i) ?: continue
            val at = o.optInt("n", -1) - 1
            val name = nameAt(at) ?: continue
            val text = o.optString("text")
            if (text.isBlank() || name in done) continue
            val want = sourceNumber(at)
            val got = headingNumber(text)
            if (want != null && got != null && want != got) {
                log("! $label: the reply for $name is chapter $got, not $want — not saved")
                unsaved.add(name)
            } else if (!writeTranslated(tdir, name, text)) {
                writeFailed++
                unsaved.add(name)
            } else {
                saved++
                done.add(name)
                log("saved  translated/$name ($label)")
                try { store.forgetDiskBytes(folder, slug) } catch (e: Exception) {}
            }
        }
        return Filed(saved, unsaved, writeFailed)
    }

    /* Split chapters into sequential bundles whose combined output estimate
       stays within the token budget, preserving order. A single oversized
       chapter still forms its own bundle. */
    private fun chunk(items: List<Pair<String, String>>): ArrayDeque<List<Pair<String, String>>> {
        val groups = ArrayDeque<List<Pair<String, String>>>()
        var cur = ArrayList<Pair<String, String>>()
        var tok = 0
        for (it in items) {
            val t = estTokens(it.second)
            if (cur.isNotEmpty() && tok + t > BUNDLE_TOKEN_BUDGET) {
                groups.addLast(cur); cur = ArrayList(); tok = 0
            }
            cur.add(it); tok += t
        }
        if (cur.isNotEmpty()) groups.addLast(cur)
        return groups
    }

    /* build the Opus bundle request (custom_id "bundle") */
    private fun bundleRequest(
        bundle: List<Pair<String, String>>,
        glossary: Map<String, String>,
    ): JSONArray {
        val blob = bundle.mapIndexed { i, (_, txt) -> "=== CHAPTER ${i + 1} ===\n$txt" }
            .joinToString("\n\n")
        val glossaryJson = JSONArray().apply {
            for ((vi, en) in glossary) put(JSONArray().put(vi).put(en))
        }.toString()
        val user = "GLOSSARY of proper-name renderings already fixed, as [Vietnamese, English] pairs — reuse each EXACTLY:\n" +
            glossaryJson +
            "\n\nTranslate these ${bundle.size} chapter(s) together, one identical rendering per proper name across all of them. Set each chapter's `n` to its \"=== CHAPTER n ===\" number (1-${bundle.size}).\n\n" +
            blob
        val params = JSONObject()
            .put("model", OPUS)
            .put("max_tokens", MAX_TOKENS)
            /* Opus 5 thinks by default, and those tokens share MAX_TOKENS with
               the translation JSON. A packed bundle that spent the remaining
               room on thinking would truncate and be bought again. Effort is
               already medium, which is allowed with thinking off. */
            .put("thinking", JSONObject().put("type", "disabled"))
            .put("system", SYSTEM)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
            .put(
                "output_config",
                JSONObject()
                    .put("effort", EFFORT)
                    .put("format", JSONObject().put("type", "json_schema").put("schema", BUNDLE_SCHEMA)),
            )
        return JSONArray().put(JSONObject().put("custom_id", "bundle").put("params", params))
    }

    /* ---- name-pair validation, ported from the web app ----
       Enforce the glossary rules even if the model slips: drop parenthetical
       notes, collapse "a/b" alternatives to the longest, and reject pairs
       that are really sentence fragments rather than names. */
    private val VI_PARTICLES = setOf(
        "là", "của", "và", "rằng", "thì", "mà", "rồi", "đã", "đang", "sẽ",
        "thật", "cũng", "đến", "không", "nhé", "ạ", "ơi", "vậy", "nữa",
    )
    private val EN_VERBS = Regex("\\b(is|are|was|were|has|have|had|will|would|did|arrived|came|come|said|went)\\b")

    private fun cleanEnglish(raw: String): String {
        var en = raw.replace(Regex("\\s*\\([^)]*\\)"), "")
        if (en.contains("/")) en = en.split("/").map { it.trim() }.maxByOrNull { it.length } ?: ""
        return en.replace(Regex("\\s+"), " ").trim()
    }

    private fun isNamePair(vi: String, en: String): Boolean {
        val viWords = vi.split(Regex("\\s+"))
        val enWords = en.split(Regex("\\s+"))
        if (viWords.size > 7 || enWords.size > 8) return false
        if (viWords.any { it in VI_PARTICLES }) return false
        if (EN_VERBS.containsMatchIn(en)) return false   // case-sensitive: a name like "Will" stays safe
        return true
    }

    /* merge model-returned name pairs into the glossary + DB (existing win),
       so the NEXT bundle's request carries every name fixed so far */
    private fun mergeNames(
        parsed: JSONObject,
        glossary: LinkedHashMap<String, String>,
        folder: String,
        slug: String,
    ) {
        val names = parsed.optJSONArray("names") ?: return
        val newPairs = ArrayList<Pair<String, String>>()
        for (i in 0 until names.length()) {
            val o = names.optJSONObject(i) ?: continue
            val vi = o.optString("vietnamese").trim()
            val en = cleanEnglish(o.optString("english"))
            if (vi.isNotEmpty() && en.isNotEmpty() && isNamePair(vi, en) && !glossary.containsKey(vi)) {
                glossary[vi] = en; newPairs.add(vi to en)
            }
        }
        if (newPairs.isNotEmpty()) store.addNames(folder, slug, newPairs)
    }

    /* Render the novel-folder name "English (Vietnamese)" via a Sonnet batch,
       BEFORE the folder is created, so the download saves straight into the
       English-named folder. Cached in the DB, so it's translated once. A title
       batch orphaned by an app restart is recovered instead of resubmitted.
       Returns the sanitized folder name, or null if it couldn't be produced
       (caller falls back to the Vietnamese name). */
    suspend fun ensureEnglishTitle(
        vietTitle: String,
        folder: String,
        slug: String,
        isStopped: () -> Boolean,
    ): String? = withContext(Dispatchers.IO) {
        /* A cached title that is just the sanitised Vietnamese name is not a
           translation — it is the folder name a since-fixed build wrote into
           this column while claiming folder ownership. Trusting it returned
           here immediately, so the novel could never be translated again, on
           any later run, silently. Checking the value rather than deleting
           the row repairs those libraries without touching a genuine
           "English (Vietnamese)" title, which never equals this. */
        store.getTitle(folder, slug)
            ?.takeIf { it != Extractor.sanitize(vietTitle) }
            ?.let { return@withContext it }

        val now = System.currentTimeMillis()
        store.prunePending(now)

        /* recover an orphaned title batch from a previous session first */
        val orphan = store.pendingFor(folder, slug, now).firstOrNull { it.wantTitle != null }
        if (orphan != null) {
            try {
                val eng = collectTitle(orphan.batchId, isStopped)
                if (!eng.isNullOrBlank()) {
                    val english = keepTitle(folder, slug, eng, orphan.wantTitle)
                    store.removePending(orphan.batchId)
                    log("Title recovered — folder \"$english\"")
                    return@withContext english
                }
            } catch (e: StoppedException) {
                return@withContext null
            } catch (e: CancellationException) {
                /* The service is going away (Android's six hours are up),
                   which is not the batch failing. Taken for a failure, it
                   retired the record of a paid batch and sent another. */
                throw e
            } catch (e: Exception) {
                /* Offline, a rate limit, server trouble or a bad key says
                   nothing about the batch: the paid title is still on the
                   server. Retiring the record here and submitting a
                   replacement paid for the same title twice. */
                if (verdictOf(e) == Translations.RecoveryVerdict.KEEP) {
                    log("Title could not be collected this time (${e.message}); will try again next run")
                    return@withContext null
                }
                log("Title batch recovery failed — ${e.message}")
            }
            /* Still here, so the orphan gave us nothing usable — blank, or a
               batch the API no longer has. We are about to submit and pay for
               a replacement, and once that one succeeds the check at the top
               short-circuits and this row is never looked at again: it would
               sit in the table until it aged out, counted as work in flight.
               Retire it with the attempt that replaced it. */
            store.removePending(orphan.batchId)
        }

        /* submit a fresh title batch (Sonnet, plain text) */
        try {
            val params = JSONObject()
                .put("model", SONNET)
                .put("max_tokens", 200)
                .put(
                    "messages",
                    JSONArray().put(
                        JSONObject().put("role", "user").put(
                            "content",
                            "Translate this Vietnamese novel title to natural English. Reply with ONLY the translated title, nothing else:\n" + vietTitle,
                        ),
                    ),
                )
            val reqs = JSONArray().put(JSONObject().put("custom_id", "title").put("params", params))
            val id = createBatch(reqs, isStopped)
            store.addPending(folder, slug, id, emptyList(), emptyList(), now, vietTitle)
            log("[title] batch submitted; translating title…")
            val eng = collectTitle(id, isStopped)
            store.removePending(id)
            if (eng.isNullOrBlank()) return@withContext null
            keepTitle(folder, slug, eng, vietTitle)
        } catch (e: StoppedException) {
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Title translation error — ${e.message}")
            null
        }
    }

    /* poll a one-request "title" batch to completion and return its text */
    private suspend fun collectTitle(id: String, isStopped: () -> Boolean): String? {
        awaitEnd(id, "title", isStopped)
        return fetchResults(id, "title", isStopped)["title"]?.let(::messageText)
    }

    private fun keepTitle(folder: String, slug: String, english: String, vietnamese: String?): String =
        Extractor.sanitize("$english ($vietnamese)").also { store.setTitle(folder, slug, it) }

    /* translate every downloaded chapter not already present in translated/ */
    suspend fun translate(
        dir: DocumentFile,
        folder: String,
        slug: String,
        filenames: List<String>,
        isStopped: () -> Boolean,
    ) = withContext(Dispatchers.IO) {
        /* A listing that failed must not read as "nothing translated yet":
           the whole novel would be sent, and paid for, again. */
        val (tdir, done) = try { openTranslated(dir) } catch (e: Exception) { null } ?: run {
            log("Could not open the translated/ folder — not translating this run")
            return@withContext
        }

        val glossary = store.getNames(folder, slug)

        try {
            recoverPendingBatches(tdir, folder, slug, glossary, done, isStopped)
        } catch (e: StoppedException) {
            log("Translation stopped."); return@withContext
        } catch (e: CancellationException) {
            throw e   // or the first bundle would still be sent, and paid for
        } catch (e: Exception) {
            log("Batch recovery error: ${e.message}")
        }

        /* Chapters a batch is still holding. Recovery keeps that batch's
           record when it can't be collected this run, so submitting them
           again would pay for the same translation twice. */
        val nowNamed = store.urlMap(folder, slug)
        val inFlight = store.pendingFor(folder, slug, System.currentTimeMillis()).flatMap { rec ->
            (0 until rec.size).mapNotNull { rec.nameNow(it, nowNamed) }
        }.toHashSet()
        if (inFlight.isNotEmpty()) {
            log("${inFlight.size} chapter(s) are still with an unfinished batch — leaving them for it")
        }
        val uris = store.get(folder, slug)   // filename -> source document URI
        /* A batch can outlive the naming it was submitted under. Record the
           page each chapter came from so results collected later are filed by
           what the chapter IS, not by where it happened to sit. */
        val pageOf = store.fileUrls(folder, slug)
        var unreadable = 0
        val pending = filenames.filter { it !in done && it !in inFlight }.mapNotNull { fn ->
            val uri = uris[fn]?.takeIf { it.isNotEmpty() }
            if (uri == null) { unreadable++; return@mapNotNull null }
            val text = readText(uri)
            if (text == null) { unreadable++; return@mapNotNull null }
            /* not the stamps of other websites: they would be paid for, and
               come back in the English in a shape nothing recognises */
            Pair(fn, SiteStamps.strip(text))
        }
        /* Say so rather than calling the novel translated: a chapter we can't
           read is not a chapter that needs no work. */
        if (unreadable > 0) log("! $unreadable chapter(s) could not be read from the index — not translated")
        if (pending.isEmpty()) {
            log(
                if (unreadable > 0) "Translation: nothing translatable this run."
                else "Translation: everything already translated.",
            )
            return@withContext
        }

        val queue = chunk(pending)
        log("Translating ${pending.size} chapter(s) with $OPUS (Batches API) in ${queue.size} bundle(s)")

        var saved = 0
        var failed = 0
        var bundleNo = 0
        try {
            while (queue.isNotEmpty()) {
                if (isStopped()) break
                val bundle = queue.removeFirst()
                bundleNo++
                status("Translating bundle $bundleNo (${bundle.size} chapter(s))…")

                val run = runBatch(
                    bundleRequest(bundle, glossary), "translate $bundleNo",
                    folder, slug, bundle.map { it.first },
                    bundle.map { pageOf[it.first] ?: "" }, isStopped,
                )
                val msg = run.results["bundle"]

                /* a truncated bundle is unparseable structured JSON — split and
                   retry the halves so its total output fits under the ceiling */
                if (msg == null || msg.optString("stop_reason") == "max_tokens") {
                    if (msg != null && bundle.size > 1) {
                        val mid = (bundle.size + 1) / 2
                        queue.addFirst(bundle.subList(mid, bundle.size).toList())
                        queue.addFirst(bundle.subList(0, mid).toList())
                        log("! bundle $bundleNo: output truncated; splitting ${bundle.size} → $mid+${bundle.size - mid} and retrying")
                    } else {
                        failed += bundle.size
                        log("! bundle $bundleNo: ${if (msg != null) "truncated even for one chapter" else "no result"}; not saved")
                        /* No bundle in the results at all. That is not "this
                           batch is used up" — it is a batch that ran, was
                           billed, and whose output we failed to read, and the
                           id is the only handle on it. Keep the record and let
                           recovery re-read it; that path is bounded by its own
                           retry count, so a batch that really is empty still
                           ages out. */
                        if (msg == null) continue
                    }
                    store.removePending(run.id)   // consumed: split halves are new batches
                    continue
                }

                val filed = fileReply(
                    msg, tdir, folder, slug, glossary, done, "bundle $bundleNo",
                    nameAt = { bundle.getOrNull(it)?.first },
                    sourceNumber = { headingNumber(bundle[it].second) },
                )
                if (filed == null) {
                    log("! bundle $bundleNo: could not parse response"); failed += bundle.size
                    store.removePending(run.id)   // consumed, unusable
                    continue
                }
                saved += filed.saved

                /* Against what was SUBMITTED: a chapter the model left out of its
                   reply is neither saved nor failed by the filing above. */
                val unsaved = bundle.map { it.first }.filter { it !in done }
                failed += unsaved.size
                val missing = unsaved.count { it !in filed.unsaved }
                if (missing > 0) {
                    log("! bundle $bundleNo: $missing chapter(s) missing from the reply — left for a re-run")
                }
                /* The record goes unless a WRITE failed (full disk, ejected
                   card): the batch id is the only handle on results already
                   paid for, so one unwritten chapter keeps it. A chapter the
                   model left out does not: reading the same reply again cannot
                   bring it back, and the record would hold that chapter back
                   from being sent again. */
                if (filed.writeFailed == 0) {
                    store.removePending(run.id)
                } else {
                    log("! bundle $bundleNo: ${filed.writeFailed} chapter(s) not written — keeping the batch for recovery")
                }
                log("Bundle $bundleNo: ${glossary.size} names known")
            }
        } catch (e: StoppedException) {
            log("Translation stopped — in-flight batch left for recovery on the next run.")
        }
        log("Translation ${if (isStopped()) "stopped" else "done"}: $saved ok, $failed failed" +
            (if (failed > 0 || isStopped()) " (re-run to resume)" else ""))
    }

    /* Collect batches submitted by a previous session that were never collected
       (app killed, phone slept, crash, or a Stop): wait for each to end, fetch
       its results — Anthropic keeps them 29 days — and save them exactly as the
       original run would have, instead of paying to redo the work. */
    private suspend fun recoverPendingBatches(
        tdir: Uri,
        folder: String,
        slug: String,
        glossary: LinkedHashMap<String, String>,
        done: HashSet<String>,
        isStopped: () -> Boolean,
    ) {
        val now = System.currentTimeMillis()
        store.prunePending(now)
        /* title batches (wantTitle set) are recovered up front by ensureEnglishTitle */
        val mine = store.pendingFor(folder, slug, now).filter { it.wantTitle == null }
        if (mine.isEmpty()) return
        /* Where each chapter lives NOW. The names in the record are where they
           lived when the batch went out, and a rename pass — from a download
           or from a plain Check status — moves every file after an inserted or
           dropped chapter. Filing the results under the old names wrote each
           chapter's English over its neighbour, which nothing downstream could
           detect: the reader keys translations by filename alone. */
        val nowNamed = store.urlMap(folder, slug)
        val uris by lazy { store.get(folder, slug) }
        log("Found ${mine.size} unfinished batch(es) from a previous session — recovering…")
        for (rec in mine) {
            val batch = "batch …${rec.batchId.takeLast(8)}"
            try {
                awaitEnd(rec.batchId, "recover", isStopped)
                val msg = fetchResults(rec.batchId, "recover", isStopped)["bundle"]
                    ?.takeIf { it.optString("stop_reason") != "max_tokens" }
                val filed = msg?.let {
                    fileReply(
                        it, tdir, folder, slug, glossary, done, "recovered",
                        nameAt = { at -> rec.nameNow(at, nowNamed) },
                        /* From the SOURCE FILE's heading, not from its name: a
                           name is the chapter's position in the listing, the
                           heading is the number the site prints, and this app
                           exists because those two are not the same. */
                        sourceNumber = { at ->
                            rec.nameNow(at, nowNamed)?.let(uris::get)?.let(::readText)?.let(::headingNumber)
                        },
                    )
                }
                if (filed != null) log("Recovered bundle: ${filed.saved} chapter(s)")
                /* The record goes on the same rule as when a batch is collected:
                   kept while a write failed, and not for a chapter the reply
                   never held. One whose page no longer resolves has gone from
                   the novel, so it counts neither way. */
                val unaccounted = (0 until rec.size).count { i ->
                    rec.nameNow(i, nowNamed)?.let { it !in done } == true
                }
                if (unaccounted > 0 && filed != null && filed.writeFailed > 0) {
                    log("! $batch: $unaccounted chapter(s) not saved — keeping it for the next run")
                    retryLater(rec, "could not write results")
                    continue
                }
                if (unaccounted > 0) {
                    log(
                        "! $batch: $unaccounted chapter(s) were not in the " +
                            "reply — re-sending them next run",
                    )
                }
                store.removePending(rec.batchId)
            } catch (e: StoppedException) {
                log("Stopped — $batch left for the next run")
                throw e
            } catch (e: CancellationException) {
                throw e   // not one of the tries that give a batch up
            } catch (e: Exception) {
                when (verdictOf(e)) {
                    Translations.RecoveryVerdict.DROP -> {
                        log("! $batch is no longer available (${(e as? ApiException)?.code}); dropping it")
                        store.removePending(rec.batchId)
                    }
                    Translations.RecoveryVerdict.KEEP ->
                        log("! could not recover $batch this time (${e.message}); will try again next run")
                    Translations.RecoveryVerdict.COUNT -> retryLater(rec, e.message)
                }
            }
        }
    }

    /* translated/, made if the novel has none, with the chapters in it. Null
       when either folder would not list. "Chapter N.txt.gz" is Chapter N:
       matching raw names made a compressed translation look missing, and it
       was paid for again. */
    private fun openTranslated(dir: DocumentFile): Pair<Uri, HashSet<String>>? {
        fun list(docId: String) = Saf.childrenOrNull(context.contentResolver, dir.uri, docId, includeSize = false)
        val kids = list(DocumentsContract.getDocumentId(dir.uri)) ?: return null
        val docId = kids.firstOrNull { it.isDir && it.name == Translations.DIR }?.docId
            ?: return dir.createDirectory(Translations.DIR)?.let { it.uri to HashSet() }
        val done = list(docId)?.mapTo(HashSet()) { it.name.removeSuffix(".gz") } ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(dir.uri, docId) to done
    }

    /* the chapter number printed at the top of a chapter */
    private fun headingNumber(text: String): Int? =
        Extractor.parseHeading(text.lineSequence().firstOrNull().orEmpty()).first

    private fun retryLater(rec: PendingBatch, why: String?) {
        val tries = store.bumpPendingTries(rec.batchId)
        if (tries >= RECOVER_MAX_TRIES) {
            log("! batch …${rec.batchId.takeLast(8)} failed recovery $tries times ($why); giving up")
            store.removePending(rec.batchId)
        } else {
            log("! could not recover batch …${rec.batchId.takeLast(8)} ($why); will retry next run ($tries/$RECOVER_MAX_TRIES)")
        }
    }
}
