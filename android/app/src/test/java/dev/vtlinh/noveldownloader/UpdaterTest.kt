package dev.vtlinh.noveldownloader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {

    @Test
    fun `only the latest install's result counts`() {
        assertFalse(Updater.isStaleSession(current = 7, sessionId = 7))
        assertTrue(Updater.isStaleSession(current = 7, sessionId = 6))
        /* the old session is abandoned before the new one has an id */
        assertTrue(Updater.isStaleSession(current = -1, sessionId = 6))
        /* begun before this process started */
        assertFalse(Updater.isStaleSession(current = null, sessionId = 6))
    }

    @Test
    fun `a stop is only called cancelled when the user did it`() {
        assertTrue("cancelled" in InstallReceiver.abortedText("INSTALL_FAILED_ABORTED: User rejected permissions"))
        assertFalse("cancelled" in InstallReceiver.abortedText("INSTALL_FAILED_VERIFICATION_FAILURE"))
        assertFalse("cancelled" in InstallReceiver.abortedText(null))
    }

    @Test
    fun `a phone that refuses quiet installs is recognised`() {
        assertTrue(Updater.isQuietRefusal("INSTALL_FAILED_ABORTED: Permission denied"))
        assertFalse(Updater.isQuietRefusal("INSTALL_FAILED_ABORTED: User rejected permissions"))
        assertFalse(Updater.isQuietRefusal(null))
    }
}
