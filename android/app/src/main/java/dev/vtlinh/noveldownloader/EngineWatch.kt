package dev.vtlinh.noveldownloader

/* Notices that the speech engine died in the middle of a sentence.

   THE DEFECT. The next sentence starts when the engine reports the last one
   finished. An engine that is killed (Google TTS updating itself overnight is
   enough) reports nothing, so the reading went silent and stayed that way,
   with the pause bars and the notification still up.

   One look at an idle engine is not proof: it can fall between two
   sentences. Two in a row at the same sentence are. */
class EngineWatch {
    private var idleAt = -1L

    /* `sentence` is the tag of the one being spoken; `busy` is whether the
       engine says it is speaking. True once it has died on it. */
    fun died(sentence: Long, busy: Boolean): Boolean {
        val again = sentence == idleAt
        idleAt = if (busy) -1L else sentence
        return again && !busy
    }

    companion object {
        const val LOOK_MS = 4_000L
    }
}
