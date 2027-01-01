package dev.vtlinh.noveldownloader

import android.widget.EditText
import android.widget.TextView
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
        FolderPick(activity) { picked ->
            if (picked) goOn() else prefs.edit().remove(WAITING_KEY).apply()
        }

    /* The download that was waiting for a folder, now that there is one. */
    fun goOn() {
        if (prefs.libraryFolder == null) return
        val waiting = prefs.getString(WAITING_KEY, null) ?: return
        prefs.edit().remove(WAITING_KEY).apply()
        ask(waiting)
    }

    fun ask(url: String) {
        if (prefs.libraryFolder == null) {
            prefs.edit().putString(WAITING_KEY, url).apply()
            pickFolder.launch()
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

    internal companion object {
        const val WAITING_KEY = "pendingDownloadUrl"
    }
}
