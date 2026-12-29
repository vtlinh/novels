package dev.vtlinh.noveldownloader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner

/* Receives the PackageInstaller session result for a self-update. When the
   system still requires confirmation (Android < 12, or this app is not yet
   its own installer of record), it hands back the confirmation intent —
   launch it so the user gets the one-tap Install dialog. Silent installs
   never hit that branch. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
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
                val onScreen = ProcessLifecycleOwner.get().lifecycle.currentState
                    .isAtLeast(Lifecycle.State.STARTED)
                if (!onScreen) {
                    Updater.setInstallStatus(null)
                    Updater.reofferPendingUpdate(context)
                    return
                }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { context.startActivity(confirm) } catch (e: Exception) {}
            }
            PackageInstaller.STATUS_SUCCESS -> Updater.cancelUpdateNotification(context)
            /* The user turned down the system's confirmation. The build is
               fine, so say so and put the offer back. */
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                Updater.setInstallStatus("Install was cancelled — tap Install to retry.")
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
                if (status in TERMINAL) Updater.rejectPendingUpdate(context)
                val why = describe(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                Updater.setInstallStatus(why)
                Updater.notifyInstallFailed(context, why)
            }
        }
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

    private companion object {
        const val NO_STATUS = Int.MIN_VALUE

        /* verdicts on the package, not on the moment — retrying these with
           the same bytes gets the same answer */
        val TERMINAL = setOf(
            PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
        )
    }
}
