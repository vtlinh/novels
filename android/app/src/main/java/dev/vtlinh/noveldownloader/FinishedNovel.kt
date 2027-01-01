package dev.vtlinh.noveldownloader

import android.app.Activity
import android.content.Context
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* Asks whether to mark a novel as read once it has been read aloud to its
   end.

   Reading often ends with the screen off, or with the Library or another
   novel in front of the reader. So the question is stored, and put on
   whichever screen is in front, now or the next time there is one, until it
   is answered. The app may have been closed in between. */
object FinishedNovel {

    /* the slug of the novel to ask about */
    private const val ASK_KEY = "askMarkRead"

    /* all three on the main thread only */
    private var front: AppCompatActivity? = null
    private var dialog: AlertDialog? = null
    private var look: Job? = null

    val activityWatch = object : ActivityCallbacks() {
        override fun onActivityResumed(activity: Activity) {
            /* not over typing that is not saved yet */
            if (AutoInstall.isEditor(activity)) return
            front = activity as? AppCompatActivity
            ask()
        }

        /* A dialog cannot outlive its screen. The question is still stored,
           so the next screen asks it again. */
        override fun onActivityPaused(activity: Activity) {
            if (front !== activity) return
            front = null
            look?.cancel()
            dialog?.dismiss()
            dialog = null
        }
    }

    /* The novel has no more to say. Whether that is the end of the story is
       looked up when asking. */
    fun heardToTheEnd(ctx: Context, slug: String) {
        ctx.appPrefs.edit().putString(ASK_KEY, slug).apply()
        ask()
    }

    /* The story is complete and its last chapter is the one just heard.
       Either every chapter is here, or the one read aloud last is numbered as
       the last: a finished novel of which only the first part was downloaded
       is not finished by its reader. One the site never counted goes by what
       is here, as its Complete tag in the Library does. Files past the site's
       count, which cost it that tag, do not matter here. */
    fun isFinished(complete: Boolean, total: Int, local: Int, ttsPos: String?): Boolean =
        complete && ((local > 0 && local >= total) || LibraryUnread.atLast(ttsPos, total, local))

    private class Question(val slug: String, val title: String)

    private fun ask() {
        val activity = front ?: return
        val slug = activity.appPrefs.getString(ASK_KEY, null) ?: return
        if (dialog != null) return
        look?.cancel()
        look = activity.lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { runCatching { question(activity, slug) } }
            /* a database that cannot answer now is asked again next time */
            if (found.isFailure) return@launch
            val question = found.getOrNull()
            if (question == null) forget(activity, slug) else show(activity, slug, question)
        }
    }

    /* null when there is nothing to ask (any more) */
    private fun question(ctx: Context, slug: String): Question? {
        val prefs = ctx.appPrefs
        val folder = prefs.libraryFolder ?: return null
        val store = DownloadStore.of(ctx)
        val rec = store.novel(folder, slug) ?: return null
        if (ChapterImages.novelRead(prefs, rec.slug)) return null
        val local = NovelCheck.localCount(store, folder, rec)
        val ttsPos = prefs.getString(ReadingSpot.TTS_POS + slug, null)
        if (!isFinished(rec.complete, rec.total, local, ttsPos)) return null
        return Question(rec.slug, LibraryRow.title(store, folder, rec))
    }

    private fun show(activity: AppCompatActivity, asked: String, question: Question) {
        dialog = AlertDialog.Builder(activity)
            .setTitle("Mark as read?")
            .setMessage(
                "You have reached the end of \"${question.title}\". Marking it as read moves it to " +
                    "the Read tab and removes the pictures made for its chapters.",
            )
            .setPositiveButton("Yes") { _, _ ->
                forget(activity, asked)
                ReadPictures.setRead(activity, question.slug, true)
                Nav.openLibrary(activity)
                ReaderActivity.closeIdle(activity)
            }
            .setNegativeButton("No") { _, _ -> forget(activity, asked) }
            .setOnCancelListener { forget(activity, asked) }
            .setOnDismissListener { dialog = null }
            .show()
    }

    /* unless another novel has ended since */
    private fun forget(ctx: Context, slug: String) {
        val prefs = ctx.appPrefs
        if (prefs.getString(ASK_KEY, null) == slug) prefs.edit().remove(ASK_KEY).apply()
    }
}
