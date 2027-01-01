package dev.vtlinh.noveldownloader

import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* Asks for the download folder, and brings back the library saved in it
   before the folder is used (LibraryFile.adopt). `done` is told whether there
   is a folder now, except after a library was brought back: then the app
   starts again from the Library, since every open screen shows, and could
   save, the settings from before. */
class FolderPick(private val activity: AppCompatActivity, private val done: (picked: Boolean) -> Unit) {

    private val picker = activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri == null) done(false) else take(uri)
    }

    fun launch() = picker.launch(null)

    private fun take(uri: Uri, startOver: Boolean = false) {
        val wait = AlertDialog.Builder(activity).setMessage("Looking through the folder…").setCancelable(false).show()
        activity.lifecycleScope.launch {
            val found = try {
                /* to its end even if this screen goes away meanwhile */
                val app = activity.applicationContext
                withContext(NonCancellable + Dispatchers.IO) {
                    LibraryFile.adopt(app, uri, startOver).also {
                        if (it is LibraryFile.Opened.Restored && activity.isDestroyed) NovelListActivity.startAgain(app)
                    }
                }
            } finally {
                if (!activity.isDestroyed) wait.dismiss()
            }
            when (found) {
                is LibraryFile.Opened.Ready -> done(true)
                is LibraryFile.Opened.Restored -> say("Your library is back", restoredText(found.novels)) { NovelListActivity.startAgain(activity) }
                is LibraryFile.Opened.Busy ->
                    say("A download is running", "Wait until it is done, or stop it, and then pick the folder.") { done(false) }
                is LibraryFile.Opened.TooNew -> say("Update the app first", LibraryFile.TOO_NEW) { done(false) }
                is LibraryFile.Opened.Failed ->
                    say("Could not use this folder", "The app could not read the folder. Try again, or pick another one.") { done(false) }
                is LibraryFile.Opened.Damaged -> AlertDialog.Builder(activity)
                    .setTitle("The saved library is not complete")
                    .setMessage(
                        "If you are still copying this folder, wait until that is done and pick it again.\n\n" +
                            "You can also start without it. Your novels stay, but ratings, reading places and " +
                            "settings saved in the folder are not used. That saved copy is kept in the folder.",
                    )
                    .setPositiveButton("Pick it later") { _, _ -> done(false) }
                    .setNegativeButton("Start without it") { _, _ -> take(uri, startOver = true) }
                    .setOnCancelListener { done(false) }
                    .show()
            }
        }
    }

    private fun restoredText(novels: Int): String {
        val novelsText = if (novels == 1) "1 novel" else "$novels novels"
        val keyless = activity.appPrefs.getString("apiKey", "").isNullOrBlank()
        return "The app found $novelsText in this folder, with your settings, ratings and reading places." +
            if (keyless) "\n\nYour Anthropic key and Slack token are not kept in the folder, to keep them private. " +
                "Add them again in Settings if you use them." else ""
    }

    private fun say(title: String, text: String, then: () -> Unit) {
        AlertDialog.Builder(activity).setTitle(title).setMessage(text)
            .setPositiveButton("OK", null).setOnDismissListener { then() }.show()
    }
}
