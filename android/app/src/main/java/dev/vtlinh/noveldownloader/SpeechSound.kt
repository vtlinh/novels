package dev.vtlinh.noveldownloader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

fun Context.onBroadcast(vararg actions: String, then: (Intent) -> Unit): BroadcastReceiver {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = then(i)
    }
    val filter = IntentFilter().apply { actions.forEach { addAction(it) } }
    ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    return receiver
}

/* Reading aloud's place among the phone's other sounds: `pause` is called when
   something means the reading should stop. Nothing resumes by itself; the
   user presses play when they are ready.

   Audio focus is held while a reading is open, through pauses too, so the
   headset's PLAY still comes back here. Losing it in ANY form stops the
   reading: another player starting, a call, a navigation prompt. */
class SpeechSound(private val ctx: Context, private val pause: () -> Unit) {

    /* plays on the music stream */
    val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val silence = Silence(attributes)
    private val main = Handler(Looper.getMainLooper())
    private var receiver: BroadcastReceiver? = null

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        /* keeps the SYSTEM from quietly ducking us behind a notification
           chime: with this set, Android never lowers our volume and tells us
           about the request instead (as a transient loss) */
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener(
            { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> pause()
                    /* A notification's duck request arrives here looking
                       exactly like a call, so tell them apart by the audio
                       mode: a call stops the reading, a notification just
                       plays over it at full volume. */
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
                    -> pauseIfCall(0)
                }
            },
            main,
        )
        .build()

    /* Headphones disconnected or unplugged: stop right there instead of going
       on out loud on the phone's speaker. Volume turned all the way down, or
       muted: reading on unheard would only carry the listening spot past what
       was heard. */
    fun watch() {
        receiver = ctx.onBroadcast(
            AudioManager.ACTION_AUDIO_BECOMING_NOISY, VOLUME_CHANGED, MUTE_CHANGED,
        ) {
            if (it.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY || volumeOff()) pause()
        }
    }

    fun unwatch() {
        receiver?.let { ctx.unregisterReceiver(it) }
        receiver = null
    }

    /* On every play: a request that was lost is no longer held. */
    fun start() {
        try { audio.requestAudioFocus(focus) } catch (e: Exception) {}
        /* what makes us the media-button session; focus does not: see Silence */
        silence.start()
    }

    fun quiet() = silence.stop()

    fun release() {
        try { audio.abandonAudioFocusRequest(focus) } catch (e: Exception) {}
    }

    /* a muted stream reports 0 too */
    fun volumeOff(): Boolean = try {
        audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
    } catch (e: Exception) {
        false
    }

    /* The audio mode can lag the focus change by a moment, so look again a
       few times before concluding it was not a call. */
    private fun pauseIfCall(attempt: Int) {
        if (inCall()) pause()
        else if (attempt < 3) main.postDelayed({ pauseIfCall(attempt + 1) }, 250)
    }

    private fun inCall(): Boolean = try {
        audio.mode in setOf(
            AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_RINGTONE,
        )
    } catch (e: Exception) {
        false
    }

    private companion object {
        /* AudioManager's own names for these are @hide */
        const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        const val MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION"
    }
}
