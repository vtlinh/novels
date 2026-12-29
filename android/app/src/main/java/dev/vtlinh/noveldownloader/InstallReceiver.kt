package dev.vtlinh.noveldownloader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

/* Receives the PackageInstaller session result for a self-update. When the
   system still requires confirmation (Android < 12, or this app is not yet
   its own installer of record), it hands back the confirmation intent —
   launch it so the user gets the one-tap Install dialog. Silent installs
   never hit that branch. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        handle(context, intent)
        /* now, because after an automatic install nobody may open the app
           for a while */
        val done = goAsync()
        val app = context.applicationContext
        Thread { try { UpdateLog.send(app) } finally { done.finish() } }.start()
    }

    private fun handle(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, NO_STATUS)
        if (status == NO_STATUS) return               // not a session result at all
        val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (Updater.isStaleSession(session)) return
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                /* Android drops a window opened while the app is off screen,
                   without an error. Offer the install again instead. */
                if (!AutoInstall.onScreen()) {
                    UpdateLog.add(context, "Android wants a confirmation, but the app isn't open. Waiting for a tap.")
                    Updater.giveUpAutoInstall(context)
                    Updater.setInstallStatus(null)
                    Updater.reofferPendingUpdate(context)
                    return
                }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                UpdateLog.add(context, "Android asked for a confirmation.")
                try {
                    context.startActivity(confirm)
                } catch (e: Exception) {
                    UpdateLog.add(context, "The confirmation could not open (${e.message}).")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                UpdateLog.add(context, "Installed. Now on v${Updater.versionName(context)}.")
                Updater.cancelUpdateNotification(context)
            }
            /* Turned down by the user, or by the phone: Android reports a
               failed security check under this same status, and only the
               message tells them apart. The build is fine either way, so say
               what happened and put the offer back. */
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                val legacy = intent.getIntExtra(EXTRA_LEGACY_STATUS, 0)
                UpdateLog.add(context, "Stopped, code $status/$legacy: ${message ?: "no reason given"}")
                val retry = !byUser(message) && Updater.noteStoppedByPhone(context, message)
                if (retry && AutoInstall.onScreen()) {
                    UpdateLog.add(context, "Trying again with a confirmation.")
                    installAsking(context.applicationContext)
                    return
                }
                Updater.setInstallStatus(abortedText(message))
                Updater.reofferPendingUpdate(context)
            }
            /* Everything else is a failure, and every one of them used to
               land here and stop. The tap that started the install is long
               gone by now, so nothing was left saying the update didn't
               happen — the app just carried on as the old version. */
            else -> {
                /* Refusals of the package itself will refuse it identically
                   every time, so keeping the bytes and re-offering them is an
                   endless loop the user can't break. Storage and the like are
                   about this moment, not this build — those keep it. */
                Updater.giveUpAutoInstall(context)
                if (status in TERMINAL) Updater.rejectPendingUpdate(context)
                val why = describe(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                UpdateLog.add(context, "Failed, code $status: $why")
                Updater.setInstallStatus(why)
                Updater.notifyInstallFailed(context, why)
            }
        }
    }

    /* off the main thread: it copies the whole update again */
    private fun installAsking(app: Context) {
        Thread {
            Updater.installPending(app, quiet = false)?.let { why ->
                UpdateLog.add(app, why)
                Updater.setInstallStatus(why)
            }
        }.start()
    }

    private fun describe(status: Int, msg: String?): String {
        val what = when (status) {
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "The system blocked the install."
            PackageInstaller.STATUS_FAILURE_CONFLICT ->
                "It conflicts with the copy already installed — the signing key may differ."
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This build isn't compatible with the device."
            PackageInstaller.STATUS_FAILURE_INVALID -> "The downloaded APK was not valid."
            PackageInstaller.STATUS_FAILURE_STORAGE -> "There wasn't enough free storage."
            else -> "The install failed."
        }
        return if (msg.isNullOrBlank()) what else "$what ($msg)"
    }

    companion object {
        private const val NO_STATUS = Int.MIN_VALUE

        /* hidden in the SDK: the exact reason behind the public status */
        private const val EXTRA_LEGACY_STATUS = "android.content.pm.extra.LEGACY_STATUS"

        private fun byUser(message: String?) = message?.contains("User rejected") == true

        internal fun abortedText(message: String?): String =
            if (byUser(message)) {
                "Install was cancelled — tap Install to retry."
            } else {
                "Your phone stopped the install — tap Install to retry."
            }

        /* verdicts on the package, not on the moment — retrying these with
           the same bytes gets the same answer */
        private val TERMINAL = setOf(
            PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
        )
    }
}
