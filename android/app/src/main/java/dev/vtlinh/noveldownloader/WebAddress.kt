package dev.vtlinh.noveldownloader

import java.net.URI

/* The host and the path of a web address, for every rule that reads one.

   java.net.URI alone will not do: it rejects a raw space, a "|" and other
   characters outside its allowed set, and sites print addresses holding them.
   read-novel.com serves ".../chapter6-…-no-problem- 5.html" on a listing
   page, a link a browser follows without complaint. Read as "no address",
   such a chapter simply was not in the listing; positions name files, so
   every chapter after it was renamed onto its neighbour. What URI refuses is
   therefore read by hand, the way the browser reads it. */
internal object WebAddress {

    private val PARTS = Regex("^(?:[a-z][a-z0-9+.-]*://([^/?#]*))?([^?#]*)", RegexOption.IGNORE_CASE)

    private fun parsed(url: String): URI? =
        try { URI(url.trim()) } catch (e: Exception) { null }

    /* a browser takes a backslash for a slash */
    private fun byHand(url: String, part: Int) = PARTS.find(url.trim().replace('\\', '/'))?.groupValues?.get(part).orEmpty()

    /* lower case; null when the address names none */
    fun host(url: String): String? =
        (parsed(url)?.host ?: byHand(url, 1).substringAfterLast('@').substringBefore(':'))
            .lowercase().ifEmpty { null }

    /* the host with its "www." dropped: both spellings are one site */
    fun site(url: String): String? = host(url)?.removePrefix("www.")

    /* "" when there is none */
    fun path(url: String): String {
        val u = parsed(url) ?: return byHand(url, 2)
        return u.path.orEmpty()
    }

    /* one page under two hosts, as two spellings of one site serve it */
    fun sameElsewhere(a: String, b: String): Boolean {
        fun page(url: String) = path(url).trimEnd('/').lowercase()
        return host(a) != host(b) && page(a).isNotEmpty() && page(a) == page(b)
    }

    /* the last part of the path: "chapter-12" of ".../chapter-12/" */
    fun lastSegment(url: String): String = path(url).trimEnd('/').substringAfterLast('/')
}
