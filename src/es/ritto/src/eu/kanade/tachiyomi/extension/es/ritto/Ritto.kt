package eu.kanade.tachiyomi.extension.es.ritto

import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import org.jsoup.nodes.Document

@Source
abstract class Ritto : KeiSource() {

    override suspend fun getPopularMangaList(page: Int) = getCatalog(page) { addQueryParameter("orden", "vistas") }

    override suspend fun getLatestMangaList(page: Int) = getCatalog(page) { addQueryParameter("orden", "reciente") }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList) = getCatalog(page) {
        if (query.isNotBlank()) addQueryParameter("busqueda", query.trim())
        filters.filterIsInstance<UrlFilter>().forEach { it.addToUrl(this) }
    }

    // The redesigned catalogue appends: page N prints the first N * PAGE_SIZE works,
    // so each page keeps only its own slice of the grid
    private suspend fun getCatalog(page: Int, parameters: HttpUrl.Builder.() -> Unit): MangasPage {
        val url = "$baseUrl/catalogo".toHttpUrl().newBuilder()
            .apply(parameters)
            .addQueryParameter("pagina", page.toString())
            .build()
        val cards = client.get(url, Fetch.DOCUMENT).asDocument().workCards()
        return MangasPage(
            cards.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE),
            cards.size == page * PAGE_SIZE,
        )
    }

    // Catalogue, scan and author pages share these cards; the type heads the sub line
    private fun Document.workCards() = select("a.v-obra")
        .filterNot { card -> card.selectFirst(".v-solo-e")?.text()?.substringBefore("·")?.trim() == NOVEL }
        .mapNotNull { card ->
            val title = card.selectFirst(".v-obra-t") ?: return@mapNotNull null
            SManga.create().apply {
                setUrlWithoutDomain(card.absUrl("href"))
                this.title = title.text()
                thumbnailUrl = card.selectFirst("img.v-cov")?.absUrl("src")
            }
        }

    override suspend fun getMangasByUrl(url: HttpUrl, page: Int): MangasPage {
        if (url.host.removePrefix("www.") != baseUrl.toHttpUrl().host) return MangasPage(emptyList(), false)
        return when (url.pathSegments.first()) {
            "catalogo" -> getCatalog(page) {
                url.queryParameterNames.filter { it != "pagina" && it != "vista" }.forEach { name ->
                    url.queryParameterValues(name).forEach { addQueryParameter(name, it) }
                }
            }

            // Author and scan pages list all their works at once
            "autor", "scan" -> MangasPage(client.get(url, Fetch.DOCUMENT).asDocument().workCards(), false)

            else -> super.getMangasByUrl(url, page)
        }
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val segments = url.pathSegments
        if (segments.size < 2 || segments[0] != "obra") return null
        val manga = SManga.create().apply { this.url = "/obra/${segments[1]}" }
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asDocument()
        // A missing work answers 200 without the work's heading, and text novels stay out
        if (document.selectFirst(".v-ficha h1") == null || document.workType() == NOVEL) return null
        return document.toSMangaDetails().apply {
            this.url = manga.url
            initialized = true
        }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asDocument()
        // Same missing-work guard as getMangaByUrl: no heading, no update
        if (document.selectFirst(".v-ficha h1") == null) return SMangaUpdate(manga, emptyList())
        return SMangaUpdate(
            manga = document.toSMangaDetails(),
            chapters = document.chapterRows().flatMap { it.toSChapters() },
        )
    }

    // The heading line prints type, status and year, in that order: "Manga · En emisión · 2023"
    private fun Document.headingFacts() = selectFirst(".v-fi-t > p")?.text()
        ?.split("·")?.map { it.trim() } ?: emptyList()

    private fun Document.workType() = headingFacts().firstOrNull()

    private fun Document.toSMangaDetails() = SManga.create().apply {
        // The page prints several JSON-LD blocks; the work's is the Book one
        val jsonLd = select("script[type=application/ld+json]").firstNotNullOfOrNull { script ->
            script.data().takeIf { it.contains("\"@type\":\"Book\"") }?.parseAs<JsonLdDto>()
        }
        title = selectFirst(".v-ficha h1")!!.text()
        thumbnailUrl = selectFirst(".v-fi-d img.v-cov")?.absUrl("src")
        author = jsonLd?.author?.firstOrNull()?.name ?: selectFirst(".v-fi-aut a")?.text()
        artist = jsonLd?.illustrator?.firstOrNull()?.name
        val facts = headingFacts()
        val type = facts.getOrNull(0)
        genres = (listOfNotNull(type) + (jsonLd?.genre ?: emptyList())).distinct()
        status = when (facts.getOrNull(1)) {
            "En emisión" -> SManga.Status.ONGOING
            "Finalizado" -> SManga.Status.COMPLETED
            "Pausado" -> SManga.Status.ON_HIATUS
            "Cancelado" -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        }
        description = MarkdownDescription.Builder()
            .info(type, facts.getOrNull(2))
            .description(selectFirst(".v-fi-sin p"))
            .field("Scan", chapterRows().flatMap { it.versiones }.map { it.scan }.distinct())
            .altTitles(listOfNotNull(selectFirst(".v-fi-aut .v-solo-e")?.text()?.substringBefore("·")?.trim()))
            .build()
    }

    // The work page renders only the newest chapter rows; the complete list rides in the
    // page's streamed data under "filas", in the same shape the chapter DTOs describe
    private fun Document.chapterRows(): List<ChapterRowDto> {
        for (array in extractArrays(outerHtml(), "filas")) {
            // Other components stream lookalike arrays; the chapter list is the one whose versions point at chapters
            if (!array.contains("\"versiones\":[{") || !array.contains("/capitulo/")) continue
            return array.parseAs()
        }
        return emptyList()
    }

    // The redesigned work page has no related-works section
    override val supportsRelatedMangas = false

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        // The reader's pages are printed in the document itself, in reading order;
        // only this chapter's own pages carry its path
        val segments = getChapterUrl(chapter).toHttpUrl().pathSegments
        val work = segments.getOrNull(1) ?: return emptyList()
        val chapterSlug = segments.getOrNull(3) ?: return emptyList()
        val pages = Regex("""https://[^"\s]+/scans/[^"\s]+/chapters/${Regex.escape(work)}/${Regex.escape(chapterSlug)}/[^"\s]+?\.webp""")
        return pages.findAll(document.outerHtml()).map { it.value }.distinct().toList()
            .mapIndexed { i, url -> Page(i, imageUrl = url) }
    }

    override val supportsFilterFetching = true

    // The filter lists ride in the catalogue's streamed data as {nombre, slug} arrays.
    // Works carry short lists under the same keys, so the longest option list is the panel's;
    // a key with no option list at all leaves its filter out
    override suspend fun fetchFilterData(): JsonElement {
        val html = client.get("$baseUrl/catalogo", Fetch.DOCUMENT).asJsoup().outerHtml()
        return FilterDataDto(
            generos = extractOptions(html, "generos"),
            categorias = extractOptions(html, "categorias"),
            etiquetas = extractOptions(html, "etiquetas"),
        ).toJsonElement()
    }

    private fun extractOptions(html: String, key: String): List<FilterOptionDto> = extractArrays(html, key)
        .filter { it.contains("\"slug\":") && it.contains("\"nombre\":") }
        .map { it.parseAs<List<FilterOptionDto>>() }
        .maxByOrNull { it.size } ?: emptyList()

    // Streamed data escapes its quotes, sometimes twice; arrays under a key are cut out by
    // bracket counting and unescaped before parsing. Callers pick their array by what it
    // contains, so a broken one throws instead of being silently swallowed (repo lint rule)
    private fun extractArrays(html: String, key: String): List<String> {
        val arrays = mutableListOf<String>()
        for (match in Regex("""\\*"$key\\*":\[""").findAll(html)) {
            var depth = 0
            var end = match.range.last
            while (end < html.length) {
                when (html[end]) {
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
                end++
            }
            if (depth == 0 && end < html.length) {
                arrays += html.substring(match.range.last, end + 1)
                    .replace("\\\\\"", "\"").replace("\\\"", "\"")
            }
        }
        return arrays
    }

    override fun getFilterList(data: JsonElement?) = getFilters(data?.parseAs<FilterDataDto>())

    // Next.js streams late parts of the page as hidden chunks that client JS moves into <template> placeholders
    private fun Response.asDocument(): Document = asJsoup().apply {
        select("div[hidden][id^=S:]").forEach { chunk ->
            val placeholder = getElementById("P:${chunk.id().removePrefix("S:")}") ?: return@forEach
            placeholder.parent()!!.insertChildren(placeholder.siblingIndex(), chunk.childNodes())
            placeholder.remove()
            chunk.remove()
        }
    }

    companion object {
        // Text novels, listed with the comics on the site
        private const val NOVEL = "Novela"

        // Works per catalogue batch, as the redesigned site appends them (measured: 18, 36, 54, …)
        private const val PAGE_SIZE = 18
    }
}
