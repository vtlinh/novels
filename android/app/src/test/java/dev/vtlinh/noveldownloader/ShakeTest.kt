package dev.vtlinh.noveldownloader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShakeTest {

    @Test
    fun `a phone lying still is not shaken at any level`() {
        assertFalse(Shake.passes(0f, 0f, 9.81f, 1))
        assertFalse("on its side", Shake.passes(9.81f, 0f, 0f, 1))
    }

    @Test
    fun `a firmer level asks for a harder shake`() {
        assertTrue(Shake.passes(0f, 0f, 11.5f, 5))
        assertFalse(Shake.passes(0f, 0f, 11.5f, 10))
        assertTrue("falling counts as well", Shake.passes(0f, 0f, 7f, 10))
    }
}
