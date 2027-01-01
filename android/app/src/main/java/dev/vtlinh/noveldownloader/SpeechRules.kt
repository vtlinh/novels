package dev.vtlinh.noveldownloader

/* The speech edits (managed on the Speech-edits screen) a reader applies to
   each sentence before it is spoken. User rules always; the English
   abbreviation defaults only on an English chapter.

   Rules are arbitrary user-authored regexes, imported wholesale from @Voice
   files, and they run between sentences. A pattern with nested quantifiers
   backtracks exponentially, and that is not an exception, it is a hang, so no
   catch can help. They run off the main thread with a time limit (`limited`
   gives null past it), and a set that goes over is off while it stays the
   same set: trying again would cost the wait, and abandon another spinning
   thread, on every sentence. */
class SpeechRules(
    private val limited: (() -> String) -> String? = { SpeechEdits.within(BUDGET_MS, it) },
) {
    private var user: List<Pair<Regex, String>> = emptyList()
    private var defaults: List<Pair<Regex, String>> = emptyList()
    private var tooSlow: List<Any>? = null

    /* a Regex is equal only to itself */
    private fun texts(): List<Any> =
        (user + defaults).map { (re, say) -> Triple(re.pattern, re.options, say) }

    fun load(user: List<Pair<Regex, String>>, defaults: List<Pair<Regex, String>>) {
        this.user = user
        this.defaults = defaults
        if (tooSlow != texts()) tooSlow = null
    }

    fun clean(sentence: String, english: Boolean, foldCaps: Boolean, onSlow: () -> Unit): String {
        val rules = when {
            tooSlow != null -> emptyList()
            english -> user + defaults
            else -> user
        }
        /* Folding and joining ". . ." happen with no rules too: Google shouts
           an all-caps sentence. English also says 300000 as words. */
        fun apply(rules: List<Pair<Regex, String>>) =
            SpeechText.apply(rules, sentence, foldCaps, sayNumbers = english)
        if (rules.isEmpty()) return apply(rules)
        limited { apply(rules) }?.let { return it }
        tooSlow = texts()
        onSlow()
        return apply(emptyList())
    }

    private companion object {
        /* generous for any sane rule on one sentence, far short of a stall the
           user would notice between two spoken lines */
        const val BUDGET_MS = 150L
    }
}
