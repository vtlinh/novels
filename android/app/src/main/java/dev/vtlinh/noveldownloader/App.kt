package dev.vtlinh.noveldownloader

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* Watches the whole app's foreground lifecycle so the self-update check,
   the optional library status auto-check, and a TTS load all run from ANY
   screen — the reader, chapter list, etc. Previously the updater only ran
   on the old Home screen's onResume, which the "resume into the reader"
   flow skips, so auto-updates never fired. TTS had the same shape: it
   only loaded when the reader's settings sheet asked, so a return from
   the background left it missing until that sheet was opened. */
class App : Application() {

    private companion object {
        const val SAVE_EVERY_MS = 10 * 60_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        /* if we're now running the version we had cached, the update went
           through — delete the leftover APK (kept otherwise for a retry) */
        try { Updater.cleanupIfInstalled(applicationContext) } catch (e: Exception) {}
        registerActivityLifecycleCallbacks(AutoInstall.editorWatch)
        registerActivityLifecycleCallbacks(SystemBars.activityWatch)
        registerActivityLifecycleCallbacks(FinishedNovel.activityWatch)
        /* and while the app works in the background, reading aloud or
           downloading for hours after it was last left */
        scope.launch(Dispatchers.IO) {
            while (true) {
                delay(SAVE_EVERY_MS)
                LibraryFile.save(applicationContext)
            }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    AutoInstall.cancel(applicationContext)
                    scope.launch(Dispatchers.IO) {
                        UpdateLog.send(applicationContext)
                    }
                    Updater.autoCheck(applicationContext, scope)
                    TtsWarmup.onForeground(applicationContext)
                    scope.launch {
                        /* Before any of the work below, which writes the very
                           records a folder copied in would replace. */
                        val replaced = withContext(Dispatchers.IO) {
                            try { LibraryFile.sync(applicationContext) } catch (e: Exception) {
                                /* the folder in use stays in use, so the work goes on */
                                LibraryFile.log("could not look at the folder (${e.message})")
                                false
                            }
                        }
                        if (replaced) NovelListActivity.startAgain(applicationContext)
                        goOnWithWork()
                    }
                }
                override fun onStop(owner: LifecycleOwner) {
                    TtsWarmup.onBackground()
                    AutoInstall.schedule(applicationContext)
                    scope.launch(Dispatchers.IO) { LibraryFile.save(applicationContext) }
                    scope.launch(Dispatchers.IO) { UpdateLog.send(applicationContext) }
                }
            },
        )
    }

    /* What was going on, or is due, when the app comes to the front. */
    private fun goOnWithWork() {
        StatusAutoCheck.autoCheck(applicationContext, scope)
        /* Downloads first. The compress pass stands aside for a
           running download, and starting it first meant it read
           runningFlow before the resumed queue had set it — so on
           every resume the two ran over the same folders anyway. */
        try { DownloadService.resumeQueueIfNeeded(applicationContext) } catch (e: Exception) {}
        /* resume a compress/uncompress pass interrupted by an app
           kill — done on foreground so starting the service is
           allowed on Android 12+ */
        try { CompressService.resumeIfNeeded(applicationContext) } catch (e: Exception) {}
        /* Pictures run in this process. The read-aloud
           notification is what holds it once the screen
           is off. */
        try { ImageService.startIfNeeded(applicationContext) } catch (e: Exception) {}
        /* after the download queue, whose novels it leaves alone */
        ReadPictures.start(applicationContext)
        SmallPictures.start(applicationContext)
    }
}
