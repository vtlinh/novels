package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* What the reader's play button shows while TTS is coming up.

   There is no way to bind a real engine from a test, so the deciding lives
   where it can be asked instead. */
class TtsPlayTest {

    /* THE DEFECT. OnInit SUCCESS is not "can speak": voice data loads later,
       and until it does the picker is "Default" / "No voices yet…". Treating
       the connect as ready hid the spinner, showed the triangle, and a press
       flipped the button to pause and highlighted a sentence that was never
       read. */
    @Test
    fun `a connected engine with no voices is still the spinner`() {
        assertFalse(
            "an empty voice list is not a selected voice",
            TtsPlay.canSpeak(engineReady = true, hasVoices = false),
        )
        assertEquals(
            TtsPlay.Face.SPINNER,
            TtsPlay.face(speaking = false, engineReady = true, hasVoices = false),
        )
    }

    @Test
    fun `binding is the spinner, and a press must not start reading`() {
        assertFalse(TtsPlay.canSpeak(engineReady = false, hasVoices = false))
        assertEquals(
            TtsPlay.Face.SPINNER,
            TtsPlay.face(speaking = false, engineReady = false, hasVoices = false),
        )
        assertFalse(
            "voices reported before the engine is not a start",
            TtsPlay.canSpeak(engineReady = false, hasVoices = true),
        )
        assertEquals(
            TtsPlay.Face.SPINNER,
            TtsPlay.face(speaking = false, engineReady = false, hasVoices = true),
        )
    }

    @Test
    fun `only a connected engine with voices may start, and then it is the triangle`() {
        assertTrue(TtsPlay.canSpeak(engineReady = true, hasVoices = true))
        assertEquals(
            TtsPlay.Face.PLAY,
            TtsPlay.face(speaking = false, engineReady = true, hasVoices = true),
        )
    }

    /* A session that somehow is already speaking has to be stoppable. The
       spinner's tap retries a bind; pause's tap stops. Showing the spinner
       over a live session would trap the user in a read they cannot halt. */
    @Test
    fun `speaking is pause bars even if the voices have since gone`() {
        assertEquals(
            TtsPlay.Face.PAUSE,
            TtsPlay.face(speaking = true, engineReady = true, hasVoices = true),
        )
        assertEquals(
            TtsPlay.Face.PAUSE,
            TtsPlay.face(speaking = true, engineReady = true, hasVoices = false),
        )
        assertEquals(
            TtsPlay.Face.PAUSE,
            TtsPlay.face(speaking = true, engineReady = false, hasVoices = false),
        )
    }

    /* ---- loading voices without opening the settings sheet ---- */

    @Test
    fun `a just-started load does not rebind on the first tick`() {
        assertFalse("tick 0 is the bind we just did", TtsPlay.shouldRebind(0, connecting = false))
    }

    @Test
    fun `an empty list is rebound on the settings-sheet cadence`() {
        assertTrue(TtsPlay.shouldRebind(5, connecting = false))
        assertTrue(TtsPlay.shouldRebind(10, connecting = false))
        assertFalse("in between is a wait, not another bind", TtsPlay.shouldRebind(6, connecting = false))
        assertFalse("a bind already in flight is not stacked", TtsPlay.shouldRebind(5, connecting = true))
    }

    @Test
    fun `a load that never grows voices is given up, and stays given up`() {
        val wait = VoiceWait()
        val steps = List(40) { wait.loadStep(connecting = false, waitingPlay = false) }
        assertEquals(6, steps.count { it == TtsPlay.Poll.REBIND })
        assertEquals(TtsPlay.LOAD_MAX_TICKS, steps.indexOf(TtsPlay.Poll.GIVE_UP))
        assertTrue(steps.drop(TtsPlay.LOAD_MAX_TICKS).all { it == TtsPlay.Poll.GIVE_UP })
        wait.restart()
        assertEquals(TtsPlay.Poll.WAIT, wait.loadStep(connecting = false, waitingPlay = false))
    }

    /* THE DEFECT. Each poll finds the voices there, and that used to reset the
       count of the wait for the saved one. */
    @Test
    fun `a saved voice that is gone is looked for a while, not for ever`() {
        val wait = VoiceWait()
        val looks = generateSequence { wait.loaded(); wait.keepRestoring() }.take(1000).count { it }
        assertEquals(TtsPlay.RESTORE_MAX_TICKS, looks)
        wait.restart()
        assertTrue(wait.keepRestoring())
    }

    /* THE DEFECT. A play pressed on a cold engine kept the poll alive but
       froze its tick count at 0, so it never reached a rebind tick — and the
       rebind is what loads voices on some devices. */
    @Test
    fun `a waiting play still rebinds on the cadence`() {
        assertEquals(TtsPlay.Poll.REBIND, TtsPlay.pollStep(5, connecting = false, waitingPlay = true))
        assertEquals(TtsPlay.Poll.WAIT, TtsPlay.pollStep(0, connecting = false, waitingPlay = true))
        assertEquals(TtsPlay.Poll.WAIT, TtsPlay.pollStep(5, connecting = true, waitingPlay = true))
    }

    @Test
    fun `a waiting play outlasts the load budget, an idle poll does not`() {
        assertEquals(TtsPlay.Poll.WAIT, TtsPlay.pollStep(31, connecting = false, waitingPlay = true))
        assertEquals(TtsPlay.Poll.GIVE_UP, TtsPlay.pollStep(31, connecting = false, waitingPlay = false))
    }

    /* THE DEFECT. Returning to the app starts a warmup bind; opening the
       reader then shuts it down so the reader can own the only engine.
       OnInit still fires for the shut-down connection, and without this
       gate the SUCCESS path posted another poll that rebound beside the
       reader's — two connections, silent play. */
    @Test
    fun `a warmup does not continue once the reader is open`() {
        assertFalse(
            TtsPlay.shouldContinueWarmup(readerOpen = true, generation = 1, current = 1),
        )
        assertTrue(
            TtsPlay.shouldContinueWarmup(readerOpen = false, generation = 1, current = 1),
        )
    }

    @Test
    fun `a warmup OnInit from a dropped bind is stale`() {
        assertFalse(
            "onBackground bumped the token",
            TtsPlay.shouldContinueWarmup(readerOpen = false, generation = 0, current = 1),
        )
        assertFalse(
            TtsPlay.shouldContinueWarmup(readerOpen = true, generation = 0, current = 1),
        )
    }
}
