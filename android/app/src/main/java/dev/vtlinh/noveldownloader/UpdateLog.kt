package dev.vtlinh.noveldownloader

import android.content.Context
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/* What each update did, step by step, for the Logs screen. On disk, unlike
   the download log: a successful install kills the process, so lines kept in
   memory would vanish with the very thing they record.

   A copy goes to the Worker the updates come from, where it is deleted after
   two weeks, so a failed update can be looked into without the phone. It
   holds these lines and a random id. All it says about the library is the
   totals OldFormats counts, and once the names FolderListing reads, which
   Linh agreed to. */
object UpdateLog {

    private const val FILE = "update-log.txt"
    internal const val SENT_KEY = "updateLogSent"
    internal const val DEVICE_KEY = "updateLogDevice"
    internal const val MAX_LINES = 200

    /* the most the Worker takes, gzipped */
    internal const val MAX_SENT = 16 * 1024

    private fun file(context: Context) = File(context.filesDir, FILE)

    @Synchronized
    fun add(context: Context, line: String) {
        try {
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            append(file(context), "$time  $line")
        } catch (e: Exception) {}
    }

    @Synchronized
    fun read(context: Context): String =
        try { file(context).readText().trimEnd() } catch (e: Exception) { "" }

    /* Send the log if it changed since it was last sent. Blocks on the
       network, so never on the main thread. A failure is left for the next
       call: the whole log goes every time, so nothing is missed. */
    fun send(context: Context) {
        try {
            val prefs = context.appPrefs
            val (lines, stamp) = snapshot(context)
            if (lines.isEmpty() || prefs.getLong(SENT_KEY, 0L) == stamp) return
            if (post(deviceId(context), lines)) prefs.edit().putLong(SENT_KEY, stamp).apply()
        } catch (e: Exception) {}
    }

    private fun post(id: String, text: String): Boolean {
        val request = Request.Builder()
            .url("${Updater.BASE}/update-log")
            .header("x-device", id)
            .post(gzip(text).toRequestBody())
            .build()
        return Updater.client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
            .newCall(request).execute().use { it.isSuccessful }
    }

    /* For FolderListing. Under this phone's id backwards, or it would take
       the place of the log. */
    internal fun postListing(context: Context, text: String): Boolean = post(deviceId(context).reversed(), text)

    /* the lines and the file time that names this version of them */
    @Synchronized
    private fun snapshot(context: Context): Pair<String, Long> =
        read(context) to file(context).lastModified()

    /* made up on this phone, only to keep its log apart from another's */
    @Synchronized
    private fun deviceId(context: Context): String {
        val prefs = context.appPrefs
        prefs.getString(DEVICE_KEY, null)?.let { return it }
        val id = UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString(DEVICE_KEY, id).apply()
        return id
    }

    internal fun gzip(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(text.toByteArray()) }
        return out.toByteArray()
    }

    internal fun append(f: File, line: String) {
        val kept = if (f.exists()) f.readLines() else emptyList()
        f.writeText((kept + line.replace('\n', ' ')).takeLast(MAX_LINES).joinToString("\n", postfix = "\n"))
    }
}
