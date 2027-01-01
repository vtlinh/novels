package dev.vtlinh.noveldownloader

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.util.concurrent.TimeUnit

/* How the app asks a novel site for something, and what the answer tells
   the site's Pace gate. */
internal object SiteHttp {

    /* What came back. `body` is null whenever the site did not serve what was
       asked for; `status` is 0 when it did not answer at all, and `error`
       then says why. */
    class Answer<T>(
        val body: T?,
        val status: Int,
        val retryAfter: String? = null,
        val error: String? = null,
    ) {
        val slowDown get() = status == 429 || status == 503
        /* the site said this is not there, as opposed to saying nothing */
        val gone get() = isGone(status)
    }

    fun isGone(status: Int) = status == 404 || status == 410

    fun newClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    fun page(client: OkHttpClient, url: String): Answer<String> =
        send(client, { it.url(url).header("Accept-Language", "vi,en;q=0.8") }) { it.string() }

    fun file(client: OkHttpClient, request: FileRequest): Answer<ByteArray> =
        send(client, { b ->
            val form = FormBody.Builder().apply { for ((k, v) in request.form) add(k, v) }.build()
            b.url(request.url).post(form)
        }) { BookImport.readCapped(it.byteStream()) }

    private fun <T> send(
        client: OkHttpClient,
        build: (Request.Builder) -> Request.Builder,
        read: (ResponseBody) -> T,
    ): Answer<T> = try {
        val request = build(Request.Builder().header("User-Agent", DownloadEngine.UA)).build()
        client.newCall(request).execute().use { r ->
            Answer(if (r.isSuccessful) r.body?.let(read) else null, r.code, r.header("Retry-After"))
        }
    } catch (e: ImportedBook.CannotRead) {
        throw e   // it answered, with something too big to be a book
    } catch (e: Exception) {
        Answer(null, 0, error = e.message)
    }

    /* Tell the site's gate how a request sent at `sentAt` went. The pause in
       ms when this answer started one, otherwise 0. */
    fun report(site: Site, answer: Answer<*>, sentAt: Long): Long {
        if (answer.body != null) Pace.served(site)
        return if (answer.slowDown) Pace.throttled(site, answer.retryAfter, sentAt) else 0
    }

    /* Whether requests are getting through at all. A refusal is an answer:
       only when every one went without any is the phone offline, or as good as. */
    class Reach {
        @Volatile private var answered = false
        @Volatile private var silent = false
        val nothing get() = silent && !answered

        fun note(status: Int) {
            if (status == 0) silent = true else answered = true
        }
    }
}
