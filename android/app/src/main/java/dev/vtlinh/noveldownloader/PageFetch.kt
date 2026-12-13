package dev.vtlinh.noveldownloader

import android.util.Base64
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import kotlin.coroutines.resume

/* Requests made by the page open in the app's browser, rather than by the
   app itself.

   bdebooks.com sits behind Cloudflare, which turns the app's own requests
   away (HTTP 403) while the browser that is showing the very same page gets
   through. A request the page makes for itself is a browser's request, so
   it is let through as well. Each one is started in the page, its answer
   kept there, and read back a piece at a time: the browser hands script
   results over only as text, and a book file is megabytes of it.

   Main thread only, like the WebView itself. Null when the page would not
   answer, or navigated away before it had. */
class PageFetch(private val web: WebView) {

    /* GET `url` as the page's text. */
    suspend fun text(url: String): String? =
        fetchBytes("fetch(${q(url)}, {credentials: 'include'})")?.toString(Charsets.UTF_8)

    /* The file `request` posts for, whole. */
    suspend fun bytes(request: FileRequest): ByteArray? {
        val form = request.form.entries.joinToString(",") { "[${q(it.key)}, ${q(it.value)}]" }
        return fetchBytes(
            "fetch(${q(request.url)}, {method: 'POST', credentials: 'include'," +
                " body: new URLSearchParams([$form])})",
        )
    }

    /* The body `response` (a promise of a Response) answers with, carried
       over as base64: plain ASCII, so no piece boundary can split a
       character in two. */
    private suspend fun fetchBytes(response: String): ByteArray? {
        val key = start(
            "$response.then(function (r) {" +
                " if (!r.ok) throw r.status; return r.arrayBuffer(); }).then(function (buf) {" +
                " var a = new Uint8Array(buf), s = '';" +
                " for (var i = 0; i < a.length; i += 32768) s += String.fromCharCode.apply(null, a.subarray(i, i + 32768));" +
                " return btoa(s); })",
        ) ?: return null
        val b64 = read(key) ?: return null
        return withContext(Dispatchers.Default) {
            try { Base64.decode(b64, Base64.DEFAULT) } catch (e: IllegalArgumentException) { null }
        }
    }

    /* Starts `promise` in the page, its result kept under a fresh key. */
    private suspend fun start(promise: String): String? {
        val key = "k" + System.nanoTime()
        val js = "(function () { var n = window.__novelsFetch = window.__novelsFetch || {};" +
            " n.$key = {s: 'run'};" +
            " $promise.then(function (v) { n.$key = {s: 'ok', v: v}; })" +
            ".catch(function (e) { n.$key = {s: 'error', v: String(e)}; });" +
            " return 1; })()"
        return if (eval(js) == "1") key else null
    }

    /* Waits for the result under `key`, then reads it out and forgets it. */
    private suspend fun read(key: String): String? {
        val slot = "window.__novelsFetch && window.__novelsFetch.$key"
        val state = withTimeoutOrNull(TIMEOUT_MS) {
            var s = eval("($slot || {s: 'gone'}).s")
            while (s == RUNNING) {
                delay(POLL_MS)
                s = eval("($slot || {s: 'gone'}).s")
            }
            s
        }
        try {
            if (state != "\"ok\"") return null
            val length = eval("$slot.v.length").toIntOrNull() ?: return null
            if (length > MAX_CHARS) return null
            val out = StringBuilder(length)
            var at = 0
            while (at < length) {
                val piece = unquote(eval("$slot.v.substr($at, $CHUNK)")) ?: return null
                if (piece.isEmpty()) return null
                out.append(piece)
                at += piece.length
            }
            return out.toString()
        } finally {
            eval("window.__novelsFetch && delete window.__novelsFetch.$key")
        }
    }

    private suspend fun eval(js: String): String = suspendCancellableCoroutine { c ->
        web.evaluateJavascript(js) { c.resume(it ?: "null") }
    }

    /* A JavaScript string literal of `s`, quoted the way JSON quotes. */
    private fun q(s: String) = JSONArray().put(s).toString().removePrefix("[").removeSuffix("]")

    /* A script's string result, or null for anything else: a page that
       navigated away answers "null", which is not a piece of the text. */
    private fun unquote(json: String): String? =
        if (!json.startsWith("\"")) null
        else try { JSONArray("[$json]").getString(0) } catch (e: Exception) { null }

    private companion object {
        const val TIMEOUT_MS = 180_000L
        const val POLL_MS = 250L
        const val CHUNK = 512 * 1024
        const val RUNNING = "\"run\""
        /* a book file as base64 is a third longer than the file; a page is
           far smaller than either */
        const val MAX_CHARS = ImportedBook.MAX_BYTES / 3 * 4 + 4
    }
}
