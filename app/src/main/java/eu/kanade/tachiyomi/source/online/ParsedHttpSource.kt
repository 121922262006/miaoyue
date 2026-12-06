// 来自 Mihon/Tachiyomi extensions-lib 1.6（Apache License 2.0）。
package eu.kanade.tachiyomi.source.online

import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Deprecated(
    message = "In most cases sources only require a subset of the methods from this class. " +
        "Source developers should make their own implementation according to their needs.",
)
abstract class ParsedHttpSource : HttpSource() {

    override fun popularMangaParse(response: Response): MangasPage =
        mangasPage(response, popularMangaSelector(), ::popularMangaFromElement, popularMangaNextPageSelector())

    protected abstract fun popularMangaSelector(): String
    protected abstract fun popularMangaFromElement(element: Element): SManga
    protected abstract fun popularMangaNextPageSelector(): String?

    override fun searchMangaParse(response: Response): MangasPage =
        mangasPage(response, searchMangaSelector(), ::searchMangaFromElement, searchMangaNextPageSelector())

    protected abstract fun searchMangaSelector(): String
    protected abstract fun searchMangaFromElement(element: Element): SManga
    protected abstract fun searchMangaNextPageSelector(): String?

    override fun latestUpdatesParse(response: Response): MangasPage =
        mangasPage(response, latestUpdatesSelector(), ::latestUpdatesFromElement, latestUpdatesNextPageSelector())

    protected abstract fun latestUpdatesSelector(): String
    protected abstract fun latestUpdatesFromElement(element: Element): SManga
    protected abstract fun latestUpdatesNextPageSelector(): String?

    override fun mangaDetailsParse(response: Response): SManga =
        mangaDetailsParse(response.asJsoup())

    protected abstract fun mangaDetailsParse(document: Document): SManga

    override fun chapterListParse(response: Response): List<SChapter> {
        val doc = response.asJsoup()
        return doc.select(chapterListSelector()).map { chapterFromElement(it) }
    }

    protected abstract fun chapterListSelector(): String
    protected abstract fun chapterFromElement(element: Element): SChapter

    override fun pageListParse(response: Response): List<Page> =
        pageListParse(response.asJsoup())

    protected abstract fun pageListParse(document: Document): List<Page>

    override fun imageUrlParse(response: Response): String =
        imageUrlParse(response.asJsoup())

    protected abstract fun imageUrlParse(document: Document): String

    private fun mangasPage(
        response: Response,
        selector: String,
        fromElement: (Element) -> SManga,
        nextSelector: String?,
    ): MangasPage {
        val doc = response.asJsoup()
        val mangas = doc.select(selector).map(fromElement)
        val hasNext = nextSelector?.let { doc.select(it).isNotEmpty() } ?: false
        return MangasPage(mangas, hasNext)
    }
}
