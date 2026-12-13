package dev.vtlinh.noveldownloader

/* What the reader's play button shows, and whether a press may start reading.

   There is no way to bind a real TTS engine from a test, and the answer it
   gives is the whole difficulty: OnInit SUCCESS means the engine connected,
   not that it can say a word. Voice data loads lazily, and until it does the
   picker lists only "Default" with "No voices yet…".

   THE DEFECT. The button treated that connect as ready — hid the spinner,
   showed the triangle, and a press set speaking. The sentence highlighted,
   the button became pause bars, and nothing was read, because there was
   still no voice. A play that cannot speak is not a play. */
object TtsPlay {

    enum class Face { SPINNER, PLAY, PAUSE }

    /* Engine connected AND at least one voice the reader would offer. The
       locale default ("Default" in the picker) is a voice the engine already
       has, not an empty list — an empty list is "not yet", not a choice. */
    fun canSpeak(engineReady: Boolean, hasVoices: Boolean): Boolean =
        engineReady && hasVoices

    /* Speaking is pause bars so a stuck session can still be stopped. Anything
       short of being able to speak is the spinner. The triangle is only for a
       reader that can actually start. */
    fun face(speaking: Boolean, engineReady: Boolean, hasVoices: Boolean): Face = when {
        speaking -> Face.PAUSE
        !canSpeak(engineReady, hasVoices) -> Face.SPINNER
        else -> Face.PLAY
    }

    /* How a foreground load keeps asking. Voice data arrives after OnInit,
       and on some devices not until the engine is bound again — the
       settings sheet was rebinding every ~4s, which is why opening it was
       the only thing that loaded voices. */
    const val LOAD_POLL_MS = 800L
    const val LOAD_REBIND_EVERY = 5
    const val LOAD_MAX_TICKS = 30

    fun shouldRebind(ticks: Int, hasVoices: Boolean, connecting: Boolean): Boolean =
        !hasVoices && !connecting && ticks > 0 && ticks % LOAD_REBIND_EVERY == 0

    fun shouldKeepPolling(ticks: Int, hasVoices: Boolean): Boolean =
        !hasVoices && ticks < LOAD_MAX_TICKS

    enum class Poll { REBIND, WAIT, GIVE_UP }

    /* One poll tick with no voices yet. A play the reader pressed keeps the
       poll alive past the load budget, but it must still rebind on the usual
       cadence: the rebind is what loads voices on some devices, and a waiting
       play that only kept the tick count frozen never reached a rebind tick,
       so a play pressed on a cold engine did nothing until the wait ran out. */
    fun pollStep(ticks: Int, connecting: Boolean, waitingPlay: Boolean): Poll = when {
        shouldRebind(ticks, hasVoices = false, connecting) -> Poll.REBIND
        waitingPlay || shouldKeepPolling(ticks, hasVoices = false) -> Poll.WAIT
        else -> Poll.GIVE_UP
    }

    /* A warmup bind that started before the reader opened must not keep
       going. OnInit and the poll run after the constructor returns, and
       ReaderActivity.onCreate calls onBackground() — without this gate a
       late SUCCESS posts another poll, tick() rebinds at the 4s cadence,
       and two engines is how a play went silent. generation is the token
       onBackground bumps so a callback from the shut-down bind is stale
       even if the reader later closes. */
    fun shouldContinueWarmup(readerOpen: Boolean, generation: Int, current: Int): Boolean =
        !readerOpen && generation == current
}
