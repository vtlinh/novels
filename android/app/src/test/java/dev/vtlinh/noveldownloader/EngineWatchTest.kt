package dev.vtlinh.noveldownloader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineWatchTest {

    @Test
    fun anEngineIdleTwiceOnOneSentenceHasDied() {
        val watch = EngineWatch()
        assertFalse(watch.died(7, busy = false))
        assertTrue(watch.died(7, busy = false))
    }

    @Test
    fun aGapBetweenSentencesIsNotADeath() {
        val watch = EngineWatch()
        assertFalse(watch.died(7, busy = false))
        assertFalse(watch.died(8, busy = false))
        assertFalse(watch.died(8, busy = true))
        assertFalse(watch.died(8, busy = false))
    }
}
