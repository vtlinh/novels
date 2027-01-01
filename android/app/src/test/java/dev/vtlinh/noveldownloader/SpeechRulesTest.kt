package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechRulesTest {

    private var slow = false
    private var runs = 0
    private var told = 0
    private val rules = SpeechRules { work -> runs++; if (slow) null else work() }

    /* compiled afresh, as every return to the reader does */
    private fun load(user: String = "cat") =
        rules.load(listOf(Regex(user) to "dog"), listOf(Regex("Mt\\.") to "Mount"))

    private fun clean(text: String, english: Boolean = true) =
        rules.clean(text, english, foldCaps = false) { told++ }

    @Test
    fun `the built-in rules are for English only, the user's own for every language`() {
        load()
        assertEquals("a dog on Mount Tai", clean("a cat on Mt. Tai"))
        assertEquals("a dog on Mt. Tai", clean("a cat on Mt. Tai", english = false))
    }

    @Test
    fun `rules that were too slow stay off until one is changed`() {
        load()
        slow = true
        assertEquals("a cat", clean("a cat"))
        slow = false
        load()
        assertEquals("a cat", clean("a cat"))
        assertEquals("tried once, said once", listOf(1, 1), listOf(runs, told))

        load(user = "c.t")
        assertEquals("a dog", clean("a cat"))
    }
}
