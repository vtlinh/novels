package dev.vtlinh.noveldownloader

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice

/* What the app knows about Google's TTS engine, the only engine it uses.
   Held once: the reader and the foreground warmup each wrote these out,
   and two copies of "which voice is a network voice" can drift apart —
   then the warmup calls an engine ready that the reader still shows the
   spinner for. */
object GoogleTts {

    const val PACKAGE = "com.google.android.tts"

    /* Is this a voice that renders on Google's servers rather than here?

       The engine's own answer first, the name as a backstop — see
       Voices.isNetworkName. */
    fun isNetwork(v: Voice): Boolean =
        try { v.isNetworkConnectionRequired } catch (e: Exception) { false } ||
            Voices.isNetworkName(v.name.orEmpty())

    /* The voices that render on the phone, the only ones the reader offers. */
    fun offlineVoices(tts: TextToSpeech?): Sequence<Voice> = try {
        tts?.voices.orEmpty().asSequence().filter { !isNetwork(it) }
    } catch (e: Exception) {
        emptySequence()
    }

    /* Asking for every language we speak is what makes the engine start
       downloading voice data it has not yet loaded — the same kick opening
       the system TTS settings gives, without opening that screen. */
    fun kickLanguages(tts: TextToSpeech) {
        try {
            for (lang in Voices.LANGS) tts.setLanguage(Voices.localeFor(lang))
        } catch (e: Exception) {}
    }
}
