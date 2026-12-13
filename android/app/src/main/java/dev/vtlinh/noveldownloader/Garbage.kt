package dev.vtlinh.noveldownloader

import android.app.Activity
import android.content.SharedPreferences

/* Novels the user marked as garbage: slug keys (letters+digits only, see
   Ownership.normKey / Sites.slugKey) kept in prefs. The Library hides them,
   the status check skips them, and every way of starting a download — a
   share into the Library, the Browser's button — asks before fetching one
   again, with the same dialog. */
object Garbage {
    const val KEY = "garbageSlugs"

    fun all(prefs: SharedPreferences): Set<String> =
        prefs.getStringSet(KEY, emptySet()) ?: emptySet()

    fun isMarked(prefs: SharedPreferences, slugKey: String): Boolean =
        slugKey.isNotEmpty() && slugKey in all(prefs)

    fun mark(prefs: SharedPreferences, slugKey: String) =
        prefs.edit().putStringSet(KEY, all(prefs) + slugKey).apply()

    fun unmark(prefs: SharedPreferences, slugKey: String) =
        prefs.edit().putStringSet(KEY, all(prefs) - slugKey).apply()

    /* Ask before downloading a garbage-marked novel again; agreeing takes
       the mark off, then hands back to the caller's own download path. */
    fun confirmRedownload(
        activity: Activity,
        prefs: SharedPreferences,
        slugKey: String,
        onConfirmed: () -> Unit,
    ) {
        androidx.appcompat.app.AlertDialog.Builder(activity)
            .setTitle("Marked as garbage")
            .setMessage(
                "You previously marked this novel as garbage. " +
                    "Remove that status and download it again?",
            )
            .setPositiveButton("Re-download") { _, _ ->
                unmark(prefs, slugKey)
                onConfirmed()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
