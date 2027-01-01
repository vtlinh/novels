package dev.vtlinh.noveldownloader

import android.net.Uri
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/* A download asked for by hand: the Browser's button, or a link shared into
   the app. Settles what it needs first, which is a folder to save in, a word
   about a novel marked as garbage, and a key when it will be translated, and
   then hands the address to `start`. */
class DownloadAsk(private val activity: AppCompatActivity, private val start: (url: String) -> Unit) {

    private val prefs by lazy { activity.appPrefs }

    /* Kept in prefs, not a field: the picker is a separate activity, and the
       system may reclaim ours behind it. The answer then arrives at a new
       instance, where a field would be gone: the folder saved, and the
       download never started. */
    private val pickFolder =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            val waiting = prefs.getString(WAITING_KEY, null)
            prefs.edit().remove(WAITING_KEY).apply()
            if (uri != null) {
                Saf.adoptTree(activity, uri)
                waiting?.let { ask(it) }
            }
        }

    fun ask(url: String) {
        if (prefs.libraryFolder == null) {
            prefs.edit().putString(WAITING_KEY, url).apply()
            pickFolder.launch(null)
            return
        }
        val slugKey = Sites.slugKey(url)
        if (Garbage.isMarked(prefs, slugKey)) {
            Garbage.confirmRedownload(activity, prefs, slugKey) { ask(url) }
            return
        }
        val translates = prefs.getBoolean("translate", false) && !EnglishOnly.enabled(activity) &&
            Sites.forUrl(url)?.english == false
        if (translates && !hasKey()) askForKey(onSaved = { ask(url) })
        else start(url)
    }

    fun hasKey() = !prefs.getString("apiKey", "").isNullOrBlank()

    /* the same key the Settings screen keeps */
    fun askForKey(onSaved: () -> Unit, onCancel: () -> Unit = {}) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_api_key, null)
        val input = view.findViewById<EditText>(R.id.dialogApiKey)
        input.setText(prefs.getString("apiKey", ""))
        view.findViewById<TextView>(R.id.dialogApiKeyLink).setOnClickListener {
            activity.openLink(ANTHROPIC_KEYS_URL)
        }
        AlertDialog.Builder(activity)
            .setTitle("Anthropic API key")
            .setMessage("Translation needs your Anthropic API key. It costs money, charged to your Anthropic account.")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putString("apiKey", input.text.toString().trim()).apply()
                if (hasKey()) onSaved() else onCancel()
            }
            .setNegativeButton("Cancel") { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
    }

    private companion object {
        const val WAITING_KEY = "pendingDownloadUrl"
    }
}

/* The address of the novel a page belongs to, null when it names none. A
   site answers that way for a listing page, and truyenfullmoi for a chapter
   url too, whose path carries no novel id and so cannot be turned into one.
   Starting a download on that would fetch a redirect to the site's home page
   and read it as a chapter list. */
internal fun novelUrl(url: String): String? {
    val site = Sites.forUrl(url) ?: return null
    return try {
        val (base, slug) = site.normalize(url)
        base.takeIf { it.isNotEmpty() && slug.isNotEmpty() }
    } catch (e: Exception) { null }
}
