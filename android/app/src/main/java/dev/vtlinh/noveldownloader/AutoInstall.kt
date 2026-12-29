package dev.vtlinh.noveldownloader

import android.app.Activity
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner

/* Installs a downloaded update by itself once nobody is using the app: off
   screen for five minutes, nothing read aloud in that time, and no work going
   on that closing the app would cut short. A paused reading counts as quiet:
   it can stay paused for days, and the place in the novel is saved.

   A system job rather than a timer in this process: Android freezes an app
   that has left the screen, and a frozen timer never fires. */
object AutoInstall {

    const val IDLE_MS = 5 * 60 * 1000L
    private const val JOB_ID = 1

    /* Screens that may hold typing not saved yet. */
    @Volatile private var openEditors = 0
    @Volatile private var lastHold: String? = null

    fun onScreen(): Boolean = ProcessLifecycleOwner.get().lifecycle.currentState
        .isAtLeast(Lifecycle.State.STARTED)

    /* the app left the screen, or an update arrived after it had */
    fun schedule(context: Context) {
        if (Updater.pendingUpdateName(context) == null || needsTap(context)) return
        lastHold = null
        context.getSystemService(JobScheduler::class.java)?.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(context, AutoInstallJob::class.java))
                .setMinimumLatency(IDLE_MS)
                .setBackoffCriteria(IDLE_MS, JobInfo.BACKOFF_POLICY_LINEAR)
                .build(),
        )
    }

    private fun needsTap(context: Context) =
        Updater.autoInstallGaveUp(context) || Updater.quietRefused(context)

    fun cancel(context: Context) {
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
    }

    /* Tries once. True when something is in the way for now and it is worth
       trying again later. */
    fun run(context: Context): Boolean {
        val name = Updater.pendingUpdateName(context) ?: return false
        if (needsTap(context)) return false
        val hold = holdNow()
        if (hold != null) {
            if (hold != lastHold) UpdateLog.add(context, "Not installing v$name by itself yet: $hold.")
            lastHold = hold
            return true
        }
        if (!Updater.canInstall(context)) {
            UpdateLog.add(context, "Can't install v$name by itself: Novels isn't allowed to install apps.")
            return false
        }
        UpdateLog.add(context, "App unused for 5 minutes, installing v$name by itself.")
        /* asked again right before the point of no return: copying takes
           seconds, and the app may have been opened meanwhile */
        val why = Updater.installPending(context, stillWanted = { holdNow() == null })
        if (why != null) UpdateLog.add(context, why)
        return false
    }

    private fun holdNow(): String? = hold(
        onScreen = onScreen(),
        speaking = TtsService.speaking,
        quietMs = SystemClock.elapsedRealtime() - TtsService.quietSince,
        editing = openEditors > 0,
        downloading = DownloadService.runningFlow.value,
        compressing = CompressService.runningFlow.value,
        checking = StatusAutoCheck.isRunning(),
        makingPicture = ImageService.runningFlow.value && !ChapterImages.waitingForNext,
    )

    /* Why the update has to wait, or null when it can go in. */
    internal fun hold(
        onScreen: Boolean,
        speaking: Boolean,
        quietMs: Long,
        editing: Boolean,
        downloading: Boolean,
        compressing: Boolean,
        checking: Boolean,
        makingPicture: Boolean,
    ): String? = when {
        onScreen -> "the app is open"
        speaking -> "it is reading aloud"
        quietMs < IDLE_MS -> "it was reading aloud less than 5 minutes ago"
        editing -> "a page you were editing is still open"
        downloading -> "a download is running"
        compressing -> "novels are being compressed"
        checking -> "it is checking for new chapters"
        makingPicture -> "it is working on chapter pictures"
        else -> null
    }

    val editorWatch = object : Application.ActivityLifecycleCallbacks {
        private fun isEditor(a: Activity) =
            a is DocumentEditActivity || a is BookEditActivity || a is SpeechEditsActivity

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (isEditor(activity)) openEditors++
        }

        override fun onActivityDestroyed(activity: Activity) {
            if (isEditor(activity)) openEditors--
        }

        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    }
}

class AutoInstallJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext
        Thread {
            val again = try { AutoInstall.run(app) } catch (e: Exception) { false }
            jobFinished(params, again)
        }.start()
        return true
    }

    /* Opening the app cancels the job; an install being copied notices by
       itself. Leaving the app schedules a new one. */
    override fun onStopJob(params: JobParameters): Boolean = false
}
