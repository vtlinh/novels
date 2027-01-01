package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.LibraryFile.Step
import org.junit.Assert.assertEquals
import org.junit.Test

/* When a library folder is read in, and when it may be written to. */
class LibraryFileTest {

    private fun step(ours: Boolean?, records: Boolean = true, opened: Boolean = false, taken: Boolean = false) =
        LibraryFile.step(ours, records, opened, taken)

    @Test
    fun `a folder without a saved library is simply used`() {
        assertEquals(Step.NOTHING_SAVED, step(ours = null, records = false))
        assertEquals(Step.NOTHING_SAVED, step(ours = null, records = false, opened = true))
    }

    @Test
    fun `a library saved elsewhere is read in, even in the folder in use`() {
        assertEquals(Step.READ, step(ours = false))
        assertEquals(Step.READ, step(ours = false, opened = true))
        assertEquals(Step.READ, step(ours = null, opened = true))
    }

    @Test
    fun `this phone's own is read in only when it is new to the folder`() {
        assertEquals(Step.UP_TO_DATE, step(ours = true, opened = true))
        assertEquals(Step.UP_TO_DATE, step(ours = true, records = false, opened = true))
        assertEquals(Step.READ, step(ours = true))   // moved, or the database was lost
    }

    @Test
    fun `settings that arrive before the records are not a library yet`() {
        assertEquals(Step.NOT_WHOLE, step(ours = false, records = false))
        assertEquals(Step.NOT_WHOLE, step(ours = false, records = false, opened = true))
    }

    @Test
    fun `a library read in once is not read in again over later changes`() {
        assertEquals(Step.TAKEN, step(ours = false, opened = true, taken = true))
    }

    /* A save cut short must not make this phone's own file look like another's:
       it would be read in again over what changed since. */
    @Test
    fun `records are ours while a new file takes the old one's place`() {
        assertEquals(listOf(true, true, false), listOf(10L, 12L, 11L).map { LibraryFile.isExpected(it, "10 12") })
        assertEquals(false, LibraryFile.isExpected(10, null))
        assertEquals(true, LibraryFile.isExpected(-1, "10"))
    }
}
