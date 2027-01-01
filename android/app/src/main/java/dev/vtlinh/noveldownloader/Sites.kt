package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.sites.Americanliterature
import dev.vtlinh.noveldownloader.sites.Bdebooks
import dev.vtlinh.noveldownloader.sites.Freewebnovel
import dev.vtlinh.noveldownloader.sites.Gutenberg
import dev.vtlinh.noveldownloader.sites.Novelfull
import dev.vtlinh.noveldownloader.sites.Readnovel
import dev.vtlinh.noveldownloader.sites.Standardebooks
import dev.vtlinh.noveldownloader.sites.Truyenfull
import dev.vtlinh.noveldownloader.sites.Truyenfullmoi
import dev.vtlinh.noveldownloader.sites.Vivutruyen2

/* The registry. One entry per supported site; everything a site knows is in
   its own class under `sites/`, and everything the app knows about sites goes
   through the Site interface. */
object Sites {

    val all: List<Site> = listOf(
        Truyenfull, Truyenfullmoi, Novelfull, Readnovel, Freewebnovel, Vivutruyen2, Americanliterature,
        Standardebooks, Gutenberg, Bdebooks,
    )

    /* The sites the app suggests. With English only on, a Vietnamese one is
       left out here but still answers forUrl: its novels keep downloading. */
    fun offered(englishOnly: Boolean): List<Site> =
        if (englishOnly) all.filter { it.english } else all

    fun forUrl(url: String): Site? = all.firstOrNull { it.matches(url) }

    /* The address of the novel a page belongs to, null when it names none. A
       site answers that way for a listing page, and truyenfullmoi for a chapter
       url too, whose path carries no novel id and so cannot be turned into one.
       Starting a download on that would fetch a redirect to the site's home page
       and read it as a chapter list. */
    fun novelUrl(url: String): String? {
        val site = forUrl(url) ?: return null
        return try {
            val (base, slug) = site.normalize(url)
            base.takeIf { it.isNotEmpty() && slug.isNotEmpty() }
        } catch (e: Exception) { null }
    }

    /* Host the novel was downloaded from, for the info screen. Not the
       publisher line the site prints as "Source" — that is a different
       field, and collapsing them would hide that a book on novelfull.net
       is not the one on novelfull.com. www. is dropped so the two
       spellings of truyenfullmoi read as one site. Null when there is no
       URL (folder-scan) or it names no host. */
    fun website(url: String): String? = WebAddress.site(url)

    /* Normalized busy-key from a novel URL — MUST equal
       Ownership.normKey(<the slug the store records>) for the same novel,
       because these are the two halves of every "is this novel busy?" test:
       the download service publishes this key, and every guard asks with the
       record's slug.

       The site's own normalize() is the only derivation that keeps that
       promise. The last path segment is not the slug on every site:
       truyenfullmoi's novel URL ends "<slug>.<id>" — "so-13-pho-mink.1666"
       against slug "so-13-pho-mink" — so a heuristic key built from the
       segment carried the id, matched nothing, and every guard built on it
       was dead for that site: Check status renamed files under a live
       download, and the delete flows would empty a folder the engine was
       writing into. The heuristic remains only for a URL no site claims,
       where nothing can download and no guard needs the answer. */
    fun slugKey(url: String): String {
        val slug = try {
            forUrl(url)?.normalize(url)?.second?.ifEmpty { null }
        } catch (e: Exception) { null }
        return Ownership.normKey(
            slug ?: url.trimEnd('/').substringAfterLast('/').removeSuffix(".html"),
        )
    }
}
