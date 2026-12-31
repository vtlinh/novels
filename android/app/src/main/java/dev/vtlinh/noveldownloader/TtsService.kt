package dev.vtlinh.noveldownloader

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.session.MediaSessionCompat
import androidx.core.app.NotificationCompat

/* Keeps the process alive (and the CPU awake between sentences) while the
   reader's TTS is speaking, so reading continues with the screen off or the
   app in the background. Chapter-picture requests ride this same
   notification — they do not post a second one. All actual TTS work stays
   in ReaderActivity — this service holds the foreground notification and a
   partial wake lock that is only held while speaking.

   The notification uses MediaStyle so the play/pause control is centered and
   the media template stays expanded, with the chapter as the only title and
   no status line.

   Headset buttons do not come through here. They reach the reader's media
   session directly; this service once forwarded them as a broadcast, from a
   route that could not fire while there was a reader to act on it — see the
   manifest, where the pairing that made it up has been removed. */
class TtsService : Service() {

    companion object {
        private const val CHANNEL = "tts"
        const val NOTIF_ID = 2

        /* The notification's Pause/Play button → ReaderActivity's in-app
           receiver. Its only sender, so it carries no argument: it means
           whichever of the two the reader is not doing. */
        const val ACTION_TOGGLE = "dev.vtlinh.noveldownloader.TTS_TOGGLE"

        /* Whether a novel is being read aloud now, and when that last
           stopped (elapsedRealtime). An update waits for quiet. */
        @Volatile var speaking = false
            private set
        @Volatile var quietSince = -AutoInstall.IDLE_MS
            private set

        private fun setSpeaking(now: Boolean) {
            if (speaking && !now) quietSince = SystemClock.elapsedRealtime()
            speaking = now
        }

        /* Starts asked for that the service has not run yet, and whether it was
           to stop meanwhile. Stopping a foreground service before it has put
           its notification up is a crash, so a stop then waits for the start.
           Main thread only. */
        private var starting = 0
        private var stopWhenStarted = false

        fun start(ctx: Context, title: String, speaking: Boolean, token: MediaSessionCompat.Token?, slug: String?) {
            setSpeaking(speaking)
            stopWhenStarted = false
            ctx.startForegroundService(
                Intent(ctx, TtsService::class.java)
                    .putExtra("title", title)
                    .putExtra("speaking", speaking)
                    .putExtra("token", token)
                    .putExtra("slug", slug),
            )
            starting++
        }

        fun stop(ctx: Context) {
            setSpeaking(false)
            if (starting > 0) stopWhenStarted = true
            else ctx.stopService(Intent(ctx, TtsService::class.java))
        }

        /* coverBitmap's last result, keyed "slug|lastModified|length";
           one novel plays at a time, so one entry is enough. */
        @Volatile private var lastCover: Pair<String, android.graphics.Bitmap?>? = null
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Read aloud", NotificationManager.IMPORTANCE_LOW),
        )

        val speaking = intent?.getBooleanExtra("speaking", true) ?: true
        @Suppress("DEPRECATION")
        val token = intent?.getParcelableExtra<MediaSessionCompat.Token>("token")

        postNotification(intent?.getStringExtra("title"), speaking, token, intent?.getStringExtra("slug"))
        starting--
        if (stopWhenStarted) {
            stopSelf(startId)   // does nothing while a later start is still to come
            return START_NOT_STICKY
        }
        /* The player notification already holds the process. Picture
           work starts here so a second notification is not needed. */
        try { ImageService.startIfNeeded(applicationContext) } catch (e: Exception) {}
        /* The CPU only needs to stay awake while actually speaking. RENEWED
           on every speaking start — the reader calls one per chapter change
           — not taken once: the timeout is a backstop against a leak, and
           taken once it became a deadline instead. An overnight listen hit
           the four-hour mark mid-book, the lock lapsed while `speaking` was
           still true, and the read stalled with the notification still
           claiming it was playing. Rolling renewal keeps the backstop (a
           leaked lock still dies within 4h of the last chapter change)
           without the deadline. */
        try { wakeLock?.release() } catch (e: Exception) {}
        wakeLock = if (speaking) {
            (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "novels:tts")
                .apply { acquire(4 * 60 * 60 * 1000L) }
        } else {
            null
        }
        return START_NOT_STICKY
    }

    private fun postNotification(
        title: String?,
        speaking: Boolean,
        token: MediaSessionCompat.Token?,
        slug: String?,
    ) {
        /* tapping the notification brings the existing task (the reader) back */
        val openIntent = PendingIntent.getActivity(
            this, 2,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleIntent = PendingIntent.getBroadcast(
            this, 3,
            Intent(ACTION_TOGGLE).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val action = NotificationCompat.Action(
            if (speaking) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            if (speaking) "Pause" else "Play",
            toggleIntent,
        )

        val mediaStyle = androidx.media.app.NotificationCompat.MediaStyle()
            .setShowActionsInCompactView(0)
        if (token != null) mediaStyle.setMediaSession(token)

        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title?.ifEmpty { null } ?: "Reading aloud")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setStyle(mediaStyle)
            .addAction(action)
        /* the novel cover becomes the media artwork — the system renders it
           as the notification's tinted background; softly blurred here */
        coverBitmap(slug)?.let { builder.setLargeIcon(it) }
        val notif = builder.build()

        androidx.core.app.ServiceCompat.startForeground(
            this, NOTIF_ID, notif,
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
    }

    /* decode the novel cover and blur it a little (cheap downscale/upscale).
       Kept between calls: start() runs at every play, pause and automatic
       chapter change, and each one decoded the full cover and scaled it
       twice. "No cover" is kept too, so a missing file is not probed again. */
    private fun coverBitmap(slug: String?): android.graphics.Bitmap? {
        if (slug.isNullOrEmpty()) return null
        val f = DownloadEngine.coverFile(this, slug)
        val key = "$slug|${f.lastModified()}|${f.length()}"
        lastCover?.let { (k, bmp) -> if (k == key) return bmp }
        val bmp = if (!f.exists()) null else try {
            android.graphics.BitmapFactory.decodeFile(f.path)?.let { src ->
                val w = (src.width / 4).coerceAtLeast(1)
                val h = (src.height / 4).coerceAtLeast(1)
                val small = android.graphics.Bitmap.createScaledBitmap(src, w, h, true)
                android.graphics.Bitmap.createScaledBitmap(small, src.width, src.height, true)
            }
        } catch (e: Exception) { null }
        lastCover = Pair(key, bmp)
        return bmp
    }

    override fun onDestroy() {
        try { wakeLock?.release() } catch (e: Exception) {}
        wakeLock = null
        super.onDestroy()
    }
}
