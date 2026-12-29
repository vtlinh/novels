package dev.vtlinh.noveldownloader

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/* Self-update against the fixed "android-latest" GitHub release: CI uploads
   the APK plus a version.json carrying the build's versionCode. On app start
   and each return to the foreground the two are compared; if the release is
   newer the APK is downloaded straight away so it's ready to go, and a
   notification offers to install it. Installing closes the app, so it waits
   for the user to tap Install, or for the app to be left alone long enough
   that nobody would notice (AutoInstall). Either one commits a
   PackageInstaller session with USER_ACTION_NOT_REQUIRED, unless this phone
   is known to refuse those (quietRefused):
   once this app is the installer of record of itself (true from the first
   self-performed update on), Android 12+ applies it with no further
   confirmation — before that the system shows its own one-tap dialog (via
   InstallReceiver). Every CI build is signed with the same committed key, so
   updates always install over the existing app. */
object Updater {
    /* Not the GitHub release directly. The repository is private, so those
       assets answer 404 to a device with no credential — every installed copy
       would quietly stop finding updates, with nothing on the device able to
       recover from it. The Worker holds a read-only GitHub token and serves
       these two files without one. It also takes the update log (UpdateLog). */
    internal const val BASE = "https://truyenfull.vtlinh87.workers.dev/app"
    private const val VERSION_URL = "$BASE/version.json"
    private const val APK_URL = "$BASE/app-release.apk"

    internal val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    @Volatile private var lastAutoCheck = 0L

    /* Opening the app from the notification's Install brings it to the
       foreground, which would run the check and post the same "update ready"
       notice again, over the install it just started. */
    fun holdAutoCheck() {
        lastAutoCheck = System.currentTimeMillis()
    }

    /* What the About page says about the install in progress, or how the last
       one ended. Null when there is nothing to say. */
    private val _installStatus = MutableStateFlow<String?>(null)
    val installStatus: StateFlow<String?> = _installStatus.asStateFlow()

    fun setInstallStatus(status: String?) {
        _installStatus.value = status
    }

    /* The session the latest Install tap committed. Null in a process that
       has not started one: a result arriving there is the only news of an
       install begun before the process died. */
    @Volatile private var currentSession: Int? = null
    private const val PREPARING_SESSION = -1

    /* Whether that session asked Android to skip its confirmation. Null when
       this process did not start it. */
    @Volatile private var currentQuiet: Boolean? = null

    /* Every commit reports to the same receiver, so a session abandoned to
       make room for a new one must not be read as the new one's result. */
    fun isStaleSession(sessionId: Int): Boolean = isStaleSession(currentSession, sessionId)

    internal fun isStaleSession(current: Int?, sessionId: Int): Boolean =
        current != null && sessionId != current

    /* Runs whenever the app is brought to the foreground (from ANY screen —
       ProcessLifecycleOwner), throttled to once a minute. Fetches a newer
       build as soon as it's published so it's sitting on disk ready to go,
       then posts a notification and stops — installing is the user's call,
       made by tapping Install. Downloading can't interrupt a download or a
       reading session the way installing could, so it isn't held back for
       them. */
    fun autoCheck(context: Context, scope: kotlinx.coroutines.CoroutineScope) {
        val now = System.currentTimeMillis()
        if (now - lastAutoCheck < 60_000) return
        lastAutoCheck = now
        scope.launch {
            val latest = latestVersion() ?: return@launch
            if (latest.first <= currentVersionCode(context)) return@launch
            /* a build this device already refused isn't news — offering it
               again just replaces the reason it failed with another prompt */
            if (isRejected(context, latest.first)) return@launch
            val apk = ensureApk(context, latest.first)
            if (apk == null) {
                UpdateLog.add(context, "v${latest.second} is out but could not be downloaded.")
                return@launch
            }
            if (apk.length() <= 0L) return@launch
            rememberPendingName(context, latest.second)
            notifyUpdateReady(context, latest.second, notesFromApk(apk, latest.second))
            /* the app may have been left while this was downloading */
            if (!AutoInstall.onScreen()) AutoInstall.schedule(context)
        }
    }

    /* ---- "update ready" notification ---- */

    /* A new id: Android freezes a channel's importance on first
       create, and the old "updates" channel was LOW — same as
       downloads. HIGH ranks above those. */
    const val UPDATE_CHANNEL = "updates_high"
    const val UPDATE_IMPORTANCE = NotificationManager.IMPORTANCE_HIGH
    private const val LEGACY_UPDATE_CHANNEL = "updates"
    private const val UPDATE_NOTIF_ID = 4711
    /* Its own slot. Sharing 4711 meant the next foreground's "update ready"
       overwrote the explanation of why the last install failed — and with a
       build the OS keeps rejecting, that is an endless nag the user can never
       read the reason for. */
    private const val FAILED_NOTIF_ID = 4712
    /* the versionCode of a build this device refused to install, so we stop
       offering that exact one */
    private const val REJECTED_VERSION_KEY = "rejectedUpdateCode"
    /* the versionCode of a build that could not go in without the user */
    private const val AUTO_GAVE_UP_KEY = "autoInstallGaveUpCode"
    /* the phone's system build that refuses installs without a confirmation */
    private const val QUIET_REFUSED_KEY = "quietInstallRefusedBy"
    const val ACTION_INSTALL_UPDATE = "dev.vtlinh.noveldownloader.INSTALL_UPDATE"
    private const val PENDING_NAME_KEY = "pendingUpdateName"

    /* remember the human-facing version name of what we just downloaded, so
       the Install prompts can name it rather than showing a build number */
    fun rememberPendingName(context: Context, versionName: String) {
        prefs(context).edit().putString(PENDING_NAME_KEY, versionName).apply()
    }

    /* version name of the downloaded-but-not-installed build, if any */
    fun pendingUpdateName(context: Context): String? {
        val cached = prefs(context).getLong(CACHED_VERSION_KEY, -1L)
        if (cached <= currentVersionCode(context)) return null
        val f = apkFile(context)
        if (!f.exists() || f.length() <= 0L) return null
        return prefs(context).getString(PENDING_NAME_KEY, null) ?: cached.toString()
    }

    private fun ensureUpdateChannel(nm: NotificationManager) {
        try { nm.deleteNotificationChannel(LEGACY_UPDATE_CHANNEL) } catch (e: Exception) {}
        nm.createNotificationChannel(
            NotificationChannel(UPDATE_CHANNEL, "Updates", UPDATE_IMPORTANCE),
        )
    }

    /* This version's notes from the downloaded APK — not the running
       app's changelog, which is the previous build. */
    fun pendingUpdateNotes(context: Context): String? {
        val name = pendingUpdateName(context) ?: return null
        val notes = notesFromApk(apkFile(context), name)
        return notes.ifEmpty { null }
    }

    internal fun notesFromApk(apk: File, versionName: String): String {
        if (versionName.isEmpty() || !apk.exists() || apk.length() <= 0L) return ""
        return try {
            ZipFile(apk).use { zip ->
                val entry = zip.getEntry("assets/changelog.tsv") ?: return ""
                val tsv = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                ReleaseNotes.renderVersion(tsv, versionName)
            }
        } catch (e: Exception) {
            ""
        }
    }

    private fun notifyUpdateReady(context: Context, versionName: String, notes: String = "") {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        try {
            ensureUpdateChannel(nm)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0)
            /* An activity, not a receiver: Android 12+ stops a receiver
               started from a notification from opening any window, so with
               the app off screen the system's confirmation never appeared
               and the tap did nothing. */
            val install = PendingIntent.getActivity(
                context, 1,
                Intent(context, AboutActivity::class.java)
                    .setAction(ACTION_INSTALL_UPDATE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                flags,
            )
            val open = PendingIntent.getActivity(
                context, 2,
                Intent(context, AboutActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                flags,
            )
            val fallback = "Downloaded. Tap Install to update."
            val detail = if (notes.isNotEmpty()) notes else fallback
            val short = notes.lineSequence().firstOrNull { it.isNotEmpty() } ?: fallback
            val builder = NotificationCompat.Builder(context, UPDATE_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Update ready — v$versionName")
                .setContentText(short)
                .setContentIntent(open)
                .addAction(0, "Install", install)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                /* re-posted on every foreground while it sits unused —
                   alert once so it doesn't nag */
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
            if (notes.isNotEmpty()) {
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            }
            nm.notify(UPDATE_NOTIF_ID, builder.build())
        } catch (e: Exception) {}
    }

    /* An install session reports its outcome asynchronously, long after the
       tap that started it. A failure that goes nowhere leaves the button
       reading "Installing…" for good and the user with no idea why nothing
       happened — so put the reason in the shade, reusing the slot the
       "update ready" notification has already vacated by this point. */
    fun notifyInstallFailed(context: Context, reason: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        try {
            ensureUpdateChannel(nm)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0)
            val open = PendingIntent.getActivity(
                context, 2,
                Intent(context, AboutActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                flags,
            )
            nm.notify(
                FAILED_NOTIF_ID,
                NotificationCompat.Builder(context, UPDATE_CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle("Update could not be installed")
                    .setContentText(reason)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
        } catch (e: Exception) {}
    }

    fun cancelUpdateNotification(context: Context) {
        try {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm?.cancel(UPDATE_NOTIF_ID)
            /* Clear the failure notice too. Splitting the ids stopped "update
               ready" from overwriting the reason an install failed — but left
               that reason with nothing to remove it, so it sat in the shade
               after a later attempt had already succeeded. */
            nm?.cancel(FAILED_NOTIF_ID)
        } catch (e: Exception) {}
    }

    /* has this device already refused this exact build? */
    fun isRejected(context: Context, versionCode: Long): Boolean =
        versionCode >= 0 && prefs(context).getLong(REJECTED_VERSION_KEY, -1L) == versionCode

    /* An automatic install of the waiting build needed the user, or failed.
       Trying it again on every exit would only fail the same way, so it is
       left for a tap. The next build gets its own try. */
    fun giveUpAutoInstall(context: Context) {
        prefs(context).edit()
            .putLong(AUTO_GAVE_UP_KEY, prefs(context).getLong(CACHED_VERSION_KEY, -1L)).apply()
    }

    fun autoInstallGaveUp(context: Context): Boolean {
        val cached = prefs(context).getLong(CACHED_VERSION_KEY, -1L)
        return cached >= 0 && prefs(context).getLong(AUTO_GAVE_UP_KEY, -1L) == cached
    }

    /* Xiaomi's HyperOS stops every install that asks to skip the confirmation,
       unless it knows the installer, and shows nothing. Tapping again within
       half a minute used to work only because Android won't skip the
       confirmation twice that soon. Kept per system build and per Android
       version this app is built for, since both decide what the phone allows:
       a change to either gets a fresh try. */
    fun quietRefused(context: Context): Boolean =
        prefs(context).getString(QUIET_REFUSED_KEY, null) == quietRules(context)

    private fun quietRules(context: Context) =
        "${Build.FINGERPRINT} ${context.applicationInfo.targetSdkVersion}"

    /* The phone, not the user, stopped an install. Remembers it if the phone
       won't skip the confirmation, and returns whether asking for one is worth
       a try: not when this install already did. */
    fun stoppedByPhone(context: Context, message: String?): Boolean {
        if (currentQuiet != false && isQuietRefusal(message) && !quietRefused(context)) {
            prefs(context).edit().putString(QUIET_REFUSED_KEY, quietRules(context)).apply()
            UpdateLog.add(context, "This phone won't install without a confirmation, so updates will wait for a tap.")
        }
        return currentQuiet == true
    }

    internal fun isQuietRefusal(message: String?): Boolean =
        message?.contains("Permission denied") == true

    /* The install didn't happen but the build is fine — a dismissed
       confirmation, or a session we abandoned ourselves. Put the "ready to
       install" notification back so the tap is still there to make; without
       it the notification was already cancelled and nothing said anything,
       leaving the update to reappear only on some later foreground check. */
    fun reofferPendingUpdate(context: Context) {
        val name = pendingUpdateName(context) ?: return
        notifyUpdateReady(context, name, pendingUpdateNotes(context) ?: "")
    }

    /* The OS rejected this exact build — a signing mismatch, an incompatible
       or malformed package. Re-committing the same bytes will be refused
       again just as flatly, so drop them and stop offering it. A later
       versionCode is a different question and downloads normally. */
    fun rejectPendingUpdate(context: Context) {
        val cached = prefs(context).getLong(CACHED_VERSION_KEY, -1L)
        try { apkFile(context).delete() } catch (e: Exception) {}
        prefs(context).edit()
            .remove(CACHED_VERSION_KEY)
            .remove(PENDING_NAME_KEY)
            .putLong(REJECTED_VERSION_KEY, cached)
            .apply()
        cancelUpdateNotification(context)
    }

    /* Install the APK autoCheck already fetched. One at a time: a tap can land
       while an automatic install is still copying. `stillWanted` is asked once
       more just before the commit, after which nothing can stop it.

       Returns what went wrong, to show the user. Null when there is nothing
       to report: the update was handed over, or no longer wanted. "Nothing to
       install" and "the system refused" need telling apart, because a shared
       `false` once reported both as a missing file and left a real failure
       permanently stuck. */
    @Synchronized
    fun installPending(
        context: Context,
        quiet: Boolean = !quietRefused(context),
        stillWanted: () -> Boolean = { true },
    ): String? {
        val cached = prefs(context).getLong(CACHED_VERSION_KEY, -1L)
        if (cached <= currentVersionCode(context)) return "There is no newer version waiting."
        val f = apkFile(context)
        if (!f.exists() || f.length() <= 0L) {
            /* the cache directory is evictable and "Clear cache" wipes it,
               while the marker in prefs survives — drop the marker so the
               next check downloads it again instead of pointing at nothing */
            prefs(context).edit().remove(CACHED_VERSION_KEY).remove(PENDING_NAME_KEY).apply()
            return "The downloaded update was no longer on the device. It will be fetched again."
        }
        return try {
            currentSession = PREPARING_SESSION
            abandonSessions(context)
            install(context, f, quiet, stillWanted)
            null
        } catch (e: Exception) {
            /* createSession/openWrite/commit threw — low storage, or the
               install permission revoked since we checked. Nothing here
               cleared the cache, and fetchApk short-circuits on a cached
               file, so the update was wedged for good. Drop it and let the
               next check start clean. */
            try { apkFile(context).delete() } catch (e2: Exception) {}
            prefs(context).edit().remove(CACHED_VERSION_KEY).remove(PENDING_NAME_KEY).apply()
            "The system refused to start the install (${e.message}). It will be downloaded again."
        }
    }

    /* Android requires a per-app "Install unknown apps" grant before an app
       can install packages. Without it, PackageInstaller is blocked with
       "Prevented … from installing another app". */
    fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /* deep-link straight to this app's "Install unknown apps" toggle */
    fun openInstallPermission(context: Context) {
        try {
            context.startActivity(
                Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
            try {
                context.startActivity(
                    Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (e2: Exception) {}
        }
    }

    fun currentVersionCode(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return PackageInfoCompat.getLongVersionCode(info)
    }

    fun versionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"

    /* Android only skips its confirmation when the app installed itself last
       time, so the log says who did. */
    private fun installedBy(context: Context): String = try {
        if (Build.VERSION.SDK_INT < 30) "unknown"
        else when (val by = context.packageManager
            .getInstallSourceInfo(context.packageName).installingPackageName) {
            null -> "unknown"
            context.packageName -> "Novels itself"
            else -> by
        }
    } catch (e: Exception) { "unknown" }

    suspend fun latestVersion(): Pair<Long, String>? = withContext(Dispatchers.IO) {
        try {
            client.newCall(Request.Builder().url(VERSION_URL).build()).execute().use { r ->
                if (!r.isSuccessful) return@withContext null
                val body = r.body?.string() ?: return@withContext null
                val code = Regex("\"versionCode\"\\s*:\\s*(\\d+)")
                    .find(body)?.groupValues?.get(1)?.toLongOrNull() ?: return@withContext null
                val name = Regex("\"versionName\"\\s*:\\s*\"([^\"]+)\"")
                    .find(body)?.groupValues?.get(1) ?: code.toString()
                Pair(code, name)
            }
        } catch (e: Exception) {
            null
        }
    }

    private const val APK_NAME = "update.apk"
    private const val CACHED_VERSION_KEY = "cachedApkVersion"

    private fun apkFile(context: Context) = File(context.cacheDir, APK_NAME)
    private fun prefs(context: Context) =
        context.getSharedPreferences("app", Context.MODE_PRIVATE)

    /* Return a ready-to-install APK for `versionCode`, downloading it ONLY if
       we don't already have that exact version cached. Every install (and every
       retry, across process restarts) reuses this single file until a newer
       version supersedes it.

       One download at a time: the foreground check, the home-screen banner and
       the About button all call this, and without the lock two of them can
       write the same .part file at once and produce a corrupt APK. Whoever
       waits finds the finished file cached and returns straight away. */
    private val apkLock = Mutex()

    suspend fun ensureApk(context: Context, versionCode: Long): File? = withContext(Dispatchers.IO) {
        apkLock.withLock { fetchApk(context, versionCode) }
    }

    private fun fetchApk(context: Context, versionCode: Long): File? {
        val f = apkFile(context)
        if (f.exists() && f.length() > 0 &&
            prefs(context).getLong(CACHED_VERSION_KEY, -1L) == versionCode
        ) {
            return f   // already downloaded this version
        }
        /* download to a .part file and rename on completion, so a kill
           mid-transfer can never leave a truncated file sitting where a
           complete APK belongs */
        val part = File(context.cacheDir, "$APK_NAME.part")
        return try {
            client.newCall(Request.Builder().url(APK_URL).build()).execute().use { r ->
                /* Not before we know the download can happen. The release's
                   version.json and its APK are published as separate uploads,
                   so there is a window on every release where the new version
                   is advertised and the APK is still going up — and clearing
                   the marker first threw away a perfectly good APK the user
                   was one tap from installing, orphaning it in the cache
                   where nothing would reclaim it. */
                if (!r.isSuccessful) return null
                val stream = r.body?.byteStream() ?: return null
                prefs(context).edit().remove(CACHED_VERSION_KEY).apply()
                stream.use { input -> part.outputStream().use { out -> input.copyTo(out) } }
            }
            if (part.length() <= 0L) return null
            try { f.delete() } catch (e: Exception) {}
            if (!part.renameTo(f)) {
                part.copyTo(f, overwrite = true)
                part.delete()
            }
            prefs(context).edit().putLong(CACHED_VERSION_KEY, versionCode).apply()
            f
        } catch (e: Exception) {
            /* a partial download is useless — drop it so we start clean */
            try { part.delete() } catch (e2: Exception) {}
            try { f.delete() } catch (e2: Exception) {}
            prefs(context).edit().remove(CACHED_VERSION_KEY).apply()
            null
        }
    }

    /* delete the cached APK and its version marker, and drop the "ready to
       install" notification along with it — there's nothing left to install */
    fun cleanupApk(context: Context) {
        try { apkFile(context).delete() } catch (e: Exception) {}
        prefs(context).edit().remove(CACHED_VERSION_KEY).remove(PENDING_NAME_KEY).apply()
        cancelUpdateNotification(context)
    }

    /* Called on app start: if the running version is already at (or past) the
       cached APK's version, the update went through (or is moot) — clean it up.
       Otherwise the cached APK is kept for a retry. */
    fun cleanupIfInstalled(context: Context) {
        val cached = prefs(context).getLong(CACHED_VERSION_KEY, -1L)
        if (cached >= 0 && cached <= currentVersionCode(context)) cleanupApk(context)
    }

    /* Abandon any leftover PackageInstaller sessions for our own updates.
       A stalled "Installing…" leaves a committed session that never resolves;
       clearing it lets a fresh commit start clean (and stops sessions piling
       up across retries). */
    fun abandonSessions(context: Context) {
        try {
            val pi = context.packageManager.packageInstaller
            for (s in pi.mySessions) {
                try { pi.abandonSession(s.sessionId) } catch (e: Exception) {}
            }
        } catch (e: Exception) {}
    }

    /* Commit the update through PackageInstaller. Silent when permitted
       (Android 12+, this app is its own installer of record); otherwise the
       system posts its confirmation UI via InstallReceiver. The process is
       killed by the system as the update applies. */
    private fun install(context: Context, apk: File, quiet: Boolean, stillWanted: () -> Boolean) {
        val pi = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(
                if (quiet) PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                else PackageInstaller.SessionParams.USER_ACTION_REQUIRED,
            )
        }
        /* Android 14+ only honors USER_ACTION_NOT_REQUIRED silently when this
           app is the package's registered "update owner". Claim it here so
           that from the first ownership-claiming update onward, every future
           self-update installs with no banner tap. (That very first claim
           still shows one confirmation; there's no way around the initial
           handshake.) */
        if (Build.VERSION.SDK_INT >= 34) {
            params.setRequestUpdateOwnership(true)
        }
        val sessionId = pi.createSession(params)
        currentQuiet = quiet && Build.VERSION.SDK_INT >= 31
        currentSession = sessionId
        pi.openSession(sessionId).use { session ->
            session.openWrite("app.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            if (!stillWanted()) {
                UpdateLog.add(context, "Stopped before installing: the app is in use again.")
                session.abandon()
                return
            }
            UpdateLog.add(
                context,
                "Handing the update to Android ${Build.VERSION.RELEASE} " +
                    "on ${Build.MANUFACTURER} ${Build.MODEL}, build ${Build.VERSION.INCREMENTAL} " +
                    "(from v${versionName(context)}, installed by ${installedBy(context)}), " +
                    if (currentQuiet == true) "without a confirmation." else "with a confirmation.",
            )
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(
                context, 0, Intent(context, InstallReceiver::class.java), flags,
            )
            session.commit(pending.intentSender)
        }
    }
}
