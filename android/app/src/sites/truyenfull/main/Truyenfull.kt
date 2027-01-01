package dev.vtlinh.noveldownloader.sites

import dev.vtlinh.noveldownloader.Site
import dev.vtlinh.noveldownloader.SiteHelp
import dev.vtlinh.noveldownloader.WebAddress
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/* truyenfull — Vietnamese, paginated as /<slug>/trang-N/. */
object Truyenfull : Site {

    override val name = "truyenfull"
    override val headingWord = "Chương"
    override val listScope = "#list-chapter"

    /* both spellings serve the same catalogue */
    override val hosts = listOf("truyenfull.today", "truyenfull.live")

    override val blurb = "Vietnamese web novels, a large catalogue"

    override fun normalize(url: String): Pair<String, String> {
        val slug = WebAddress.path(url).trimStart('/').substringBefore('/')
        return Pair("https://${WebAddress.site(url)}/$slug/", slug)
    }

    override fun listPageUrl(base: String, slug: String, page: Int) = "${base}trang-$page/"

    private val chuongRe = Regex("chuong-\\d+")
    private val chuongNumRe = Regex("chuong-(\\d+)")
    private val trangRe = Regex("/trang-\\d+")

    override fun isChapterPath(path: String, slug: String) =
        path.contains("/$slug/") && chuongRe.containsMatchIn(path)

    /* In the chapter list, anything under the novel is a chapter except the
       listing's own page links. "Under" has to mean something actually
       follows: the pagination block sits INSIDE the chapter-list container,
       and its link back to page 1 is the novel's own canonical URL — which is
       not /trang-N and so read as a chapter, one bogus entry mid-listing that
       pushed every chapter after it a position out of place. */
    override fun isChapterInList(path: String, slug: String) =
        SiteHelp.under(path, slug) != null && !trangRe.containsMatchIn(path)

    /* The numbered links run past the end: an 18-page novel links page 21, a
       404, and the check then waits for pages that were never there. So the
       count is what the page states, or where its "last" and "next" links go
       if that is further. "Next" matters when the stated count is behind:
       every page read then still leads to the one after it, and a real page
       is never passed over. */
    override fun maxPage(doc: Document, slug: String): Int {
        val pageLink = Regex("/" + Regex.escape(slug) + "/trang-(\\d+)")
        val stated = doc.selectFirst("input#total-page")?.attr("value")?.trim()?.toIntOrNull()
        val linked = doc.select("a[href]")
            .filter { a -> listOf("Cuối", "Trang tiếp").any { it in a.text() } }
            .mapNotNull { pageLink.find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() }
        return (linked + listOfNotNull(stated)).maxOrNull() ?: SiteHelp.highestLink(doc, pageLink)
    }

    override fun chapterNumFromUrl(url: String) = SiteHelp.lastNumber(url, chuongNumRe)

    /* novel page: <h3>Trạng thái:</h3><span class="text-success">Full</span> */
    override fun isCompleted(doc: Document) =
        doc.select("span.text-success").any { SiteHelp.saysFinished(it.text()) }

    override fun title(doc: Document) = SiteHelp.metaTitle(doc)

    override fun author(doc: Document) =
        SiteHelp.infoField(doc, "Tác giả")
            ?: SiteHelp.textOf(doc, "a[itemprop=author]")
            ?: SiteHelp.textOf(doc, "a[href*=tac-gia]")

    override fun genres(doc: Document) = SiteHelp.infoField(doc, "Thể loại")

    override fun source(doc: Document) = SiteHelp.infoField(doc, "Nguồn")

    override fun statusLabel(doc: Document) = SiteHelp.infoField(doc, "Trạng thái")

    override fun description(doc: Document) = SiteHelp.descriptionText(doc)

    /* truyenfull.live dropped the schema.org tags the older pages carry and
       prints only the sentence under the stars:
       "Đánh giá: 9.7/10 từ 3 lượt". Both kinds of page are read. */
    private val ratingLineRe = Regex("Đánh giá:\\s*([\\d.]+)\\s*/\\s*([\\d.]+)\\s*từ\\s*([\\d.,]+)\\s*lượt")

    override fun rating(doc: Document): Double? = SiteHelp.schemaRating(doc)
        ?: ratingLineRe.find(doc.selectFirst(".rate")?.text().orEmpty())
            ?.destructured?.let { (value, best, votes) -> SiteHelp.scaledRating(value, best, votes) }

    override fun chapterContent(doc: Document) =
        SiteHelp.firstOf(doc, listOf("#chapter-c", ".chapter-c", "div[itemprop=articleBody]", ".box-chap"))

    override fun chapterHeading(doc: Document): Element? =
        SiteHelp.anyOf(doc, listOf("a.chapter-title", "h2 a", "h3 a", ".chapter-title", ".chapter-text"))
}
