package eu.kanade.tachiyomi.extension.es.kumanga

import android.webkit.WebResourceResponse
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.WebViewTimeoutException
import keiyoushi.utils.asJsoup
import keiyoushi.utils.decodeHex
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.textOrNull
import kotlinx.serialization.json.JsonElement
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

@Source
abstract class Kumanga : KeiSource() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(2)

    private val redirectClient by lazy { client.newBuilder().followRedirects(false).build() }

    override suspend fun getPopularMangaList(page: Int) = getSearchMangaList(page, "", FilterList())

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val document = client.get(baseUrl, Fetch.DOCUMENT).asJsoup()
        val mangas = document.select(".update_item h4 a").map { element ->
            SManga.create().apply {
                setUrlWithoutDomain(element.absUrl("href"))
                title = element.text()
                thumbnailUrl = coverUrl(url.toMangaId())
            }
        }.distinctBy { it.url }
        return MangasPage(mangas, false)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        // Text search no longer comes back in the /mangalist HTML; the site's own
        // search still runs on the ajax endpoint it has always used.
        if (query.isNotBlank()) return searchByText(page, query.trim())
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("mangalist")
            filters.filterIsInstance<CheckBoxGroup>().forEach { group ->
                val values = group.state.filter { it.state }.joinToString("-") { it.value }
                if (values.isNotEmpty()) addQueryParameter(group.param, values)
            }
            if (query.isNotBlank()) addQueryParameter("keywords", query.trim())
            addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val mangas = document.select("li.km-li-crd").map { element ->
            SManga.create().apply {
                setUrlWithoutDomain(element.attr("onclick").substringAfter("'").substringBefore("'"))
                title = element.selectFirst(".km-title-p-card")!!.text()
                thumbnailUrl = element.selectFirst("img.km-img-crd")?.absUrl("src")
            }
        }
        val hasNextPage = document.selectFirst(".section-nav-pagination a[href]:has(.fa-chevron-right)") != null
        return MangasPage(mangas, hasNextPage)
    }

    private suspend fun searchByText(page: Int, query: String): MangasPage {
        // KM-DIAG6: the site script never assigns the search token; the server
        // embeds it in the /mangalist inline state. The old extraction only
        // ever matched one value on the page: the Cloudflare analytics beacon
        // token, a site-wide constant. Candidates are now any token-shaped
        // value on the page, beacon excluded, plus the sec_token cookie. On
        // total failure the error dumps masked contexts of the first "token"
        // occurrences so the real embedding becomes visible.
        val listResponse = client.get("$baseUrl/mangalist", Fetch.DOCUMENT)
        val jar = LinkedHashMap<String, String>()
        listResponse.headers("Set-Cookie").forEach { header ->
            val pair = header.substringBefore(';').trim()
            val name = pair.substringBefore('=', "").trim()
            val value = pair.substringAfter('=', "").trim()
            if (name.isEmpty()) return@forEach
            if (value.isEmpty() || value.equals("deleted", ignoreCase = true)) {
                jar.remove(name)
            } else {
                jar[name] = value
            }
        }
        val html = listResponse.use { it.body.string() }
        val candidates = tokenCandidates(html, jar["sec_token"])
        if (candidates.isEmpty()) {
            throw IllegalStateException(
                "KM-DIAG6: sin candidatos; ${tokenContexts(html)}; cookies=${jar.keys}",
            )
        }
        val postHeaders = if (jar.isEmpty()) {
            headers
        } else {
            val cookieHeader = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
            headers.newBuilder().add("Cookie", cookieHeader).build()
        }
        for ((origin, token) in candidates) {
            val body = FormBody.Builder().apply {
                add("contentType", "manga")
                add("page", page.toString())
                add("perPage", PER_PAGE.toString())
                add("token", token)
                add("keywords", query)
            }.build()
            val text = client.post(
                "$baseUrl/backend/ajax/searchengine2.php",
                postHeaders,
                Fetch.XHR.from("$baseUrl/mangalist"),
                body,
            ).use { it.body.string() }
            if (text.isNotBlank()) {
                val result = text.parseAs<SearchResponseDto>()
                return MangasPage(result.contents.map { it.toSManga() }, page * PER_PAGE < result.totalContents)
            }
        }
        val tried = candidates.map { (origin, token) -> "$origin:${token.take(4)}…(${token.length})" }
        throw IllegalStateException(
            "KM-DIAG6: todos vacío; probados=$tried; ${tokenContexts(html)}; cookies=${jar.keys}",
        )
    }

    // Every token-shaped value on the page, labeled by origin: any "token"
    // key with a long alphanumeric value (the Cloudflare beacon token is
    // excluded by its cf-beacon context), then Jsoup carriers, then the
    // sec_token cookie value.
    private fun tokenCandidates(html: String, secToken: String?): List<Pair<String, String>> {
        val labeled = mutableListOf<Pair<String, String>>()
        val seen = HashSet<String>()
        TOKEN_VALUE_REGEX.findAll(html).forEach { match ->
            val contextStart = (match.range.first - 60).coerceAtLeast(0)
            if (html.substring(contextStart, match.range.first).contains("cf-beacon")) {
                return@forEach
            }
            val value = match.groupValues[1].ifEmpty { match.groupValues[2] }
            if (value.isNotEmpty() && seen.add(value)) labeled.add("html" to value)
        }
        val document = Jsoup.parse(html)
        document.selectFirst("input[name=token]")?.attr("value")
            ?.takeIf { it.isNotBlank() && seen.add(it) }?.let { labeled.add("html" to it) }
        document.selectFirst("meta[name*=token i]")?.attr("content")
            ?.takeIf { it.isNotBlank() && seen.add(it) }?.let { labeled.add("html" to it) }
        document.selectFirst("[data-token]")?.attr("data-token")
            ?.takeIf { it.isNotBlank() && seen.add(it) }?.let { labeled.add("html" to it) }
        if (!secToken.isNullOrBlank() && seen.add(secToken)) {
            labeled.add("sec_cookie" to secToken)
        }
        return labeled.take(MAX_TOKEN_CANDIDATES)
    }

    // Masked contexts of the first "token" occurrences on the page: long
    // values are cut to a prefix plus length so the embedding format (key,
    // punctuation, neighbours) stays readable without exposing the values.
    private fun tokenContexts(html: String): String {
        val indices = mutableListOf<Int>()
        var from = 0
        while (indices.size < MAX_TOKEN_SNIPPETS) {
            val at = html.indexOf("token", from, ignoreCase = true)
            if (at < 0) break
            indices.add(at)
            from = at + "token".length
        }
        if (indices.isEmpty()) return "tokenHits=0"
        val snippets = indices.map { at ->
            val start = (at - 40).coerceAtLeast(0)
            val end = (at + 90).coerceAtMost(html.length)
            html.substring(start, end)
                .replace(LONG_VALUE_REGEX) { "${it.value.take(6)}…(${it.value.length})" }
                .replace(WHITESPACE_REGEX, " ")
        }
        return "snippets=$snippets"
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host.removePrefix("www.") != baseUrl.toHttpUrl().host.removePrefix("www.")) return null
        if (url.pathSegments.firstOrNull() != "manga") return null
        val segment = url.pathSegments.getOrNull(1) ?: return null
        val mangaUrl = when {
            segment == "c" || segment == "leer" ->
                client.get(url, Fetch.DOCUMENT).asJsoup().selectFirst("a[href~=manga/\\d+/]")?.absUrl("href")?.toHttpUrl() ?: return null
            segment.toIntOrNull() != null -> baseUrl.toHttpUrl().newBuilder().addPathSegment("manga").addPathSegment(segment).build()
            else -> return null
        }
        val document = client.get(mangaUrl, Fetch.DOCUMENT).asJsoup()
        return parseDetails(document).apply {
            setUrlWithoutDomain(document.selectFirst("meta[property=og:url]")!!.absUrl("content"))
            initialized = true
        }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        val details = parseDetails(document).apply { url = manga.url }
        return SMangaUpdate(details, parseChapters(document))
    }

    private fun parseDetails(document: Document) = SManga.create().apply {
        title = document.selectFirst("h1.media-name__main")!!.ownText()
        thumbnailUrl = document.selectFirst("img.lazy-loaded")?.absUrl("data-src")
        description = MarkdownDescription.Builder()
            .description(document.selectFirst("#idesc")?.textOrNull()?.takeIf { it != "Sin descripción." })
            .altTitles(document.selectFirst(".media-name__alt")?.text()?.split(", ").orEmpty(), "Nombres alternativos")
            .build()
        genres = (listOfNotNull(document.infoValue("Tipo")) + document.select(".media-cats a").map { it.text() })
        status = when (document.infoValue("Estado")?.lowercase()) {
            "en emisión" -> SManga.Status.ONGOING
            "finalizado" -> SManga.Status.COMPLETED
            "abandonado" -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        }
    }

    private fun Document.infoValue(title: String) = selectFirst(".media-info-list__item:has(.media-info-list__title:contains($title)) .media-info-list__value")?.text()

    private fun parseChapters(document: Document): List<SChapter> {
        val listed = document.select(".media-chs-list a.media-chapter__link").map { element ->
            SChapter.create().apply {
                setUrlWithoutDomain(element.absUrl("href"))
                name = element.selectFirst(".media-chapter__name strong")!!.text()
            }
        }
        // The page only links the newest chapters; the full list lives in the JSON-LD block.
        val listedUrls = listed.mapTo(mutableSetOf()) { it.url }
        val others = document.select("script[type=application/ld+json]")
            .firstOrNull { it.data().contains("\"workExample\"") }
            ?.data()
            ?.parseAs<BookDto>()
            ?.workExample
            .orEmpty()
            .map { it.toSChapter() }
            .filter { it.url !in listedUrls }
        return listed + others
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val readerUrl = if (chapter.url.startsWith("/manga/leer/")) {
            getChapterUrl(chapter)
        } else {
            val upload = redirectClient.get(getChapterUrl(chapter), Fetch.DOCUMENT, ensureSuccess = false).use { response ->
                response.header("Location") ?: run {
                    if (!response.isSuccessful) throw HttpException(response.code)
                    response.asJsoup().selectFirst("a.readButton")?.absUrl("href") ?: return emptyList()
                }
            }
            baseUrl.toHttpUrl().newBuilder()
                .addPathSegments("manga/leer")
                .addPathSegment(baseUrl.toHttpUrl().resolve(upload)!!.pathSegments.last())
                .build()
                .toString()
        }
        val html = client.get(readerUrl, Fetch.DOCUMENT).body.string()
        val siteDomain = readerUrl.toHttpUrl().host.removePrefix("www.")
        val script = javaClass.getResource("/assets/pages.js")!!.readText()
        val paths = try {
            runWebView<List<String>> {
                interceptRequest { request ->
                    val path = request.url.path.orEmpty()
                    val host = request.url.host.orEmpty()
                    if (path.endsWith(".js") && (host == siteDomain || host.endsWith(".$siteDomain") || "alpinejs" in path)) {
                        proxyRequest(request, client)
                    } else {
                        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                }
                poll {
                    evaluateJs(script) { result ->
                        result.parseAs<List<String>?>()?.takeIf { it.isNotEmpty() }?.let(::resolve)
                    }
                }
                loadData(readerUrl, html)
            }
        } catch (_: WebViewTimeoutException) {
            throw IOException("No se encontró la lista de páginas")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw IOException(e.message, e)
        }
        val base = readerUrl.toHttpUrl()
        return paths.mapIndexed { index, path ->
            val url = base.resolve(path)!!
            val image = url.queryParameter("src")?.takeIf(HEX_REGEX::matches)?.decodeHex()?.decodeToString()?.toHttpUrlOrNull() ?: url
            Page(index, imageUrl = image.toString())
        }
    }

    override fun getImageRequest(page: Page): Request {
        val url = page.imageUrl!!.toHttpUrl()
        if (!url.host.endsWith(".googleusercontent.com")) return super.getImageRequest(page)
        return Request.Builder().url(url).headers(headers.newBuilder().removeAll("Referer").build()).build()
    }

    override fun getFilterList(data: JsonElement?) = FilterList(
        TypeFilter(),
        StatusFilter(),
        GenreFilter(),
    )

    private fun String.toMangaId() = baseUrl.toHttpUrl().resolve(this)!!.pathSegments[1].toInt()

    companion object {
        private val HEX_REGEX = Regex("(?:[0-9A-Fa-f]{2})+")
        private const val PER_PAGE = 24
        private const val MAX_TOKEN_CANDIDATES = 6
        private const val MAX_TOKEN_SNIPPETS = 3
        private val TOKEN_VALUE_REGEX = Regex(
            """["']?token["']?\s*[:=]\s*["']([A-Za-z0-9+/=_-]{8,128})["']|&token=([A-Za-z0-9%+/=_-]{8,128})""",
            RegexOption.IGNORE_CASE,
        )
        private val LONG_VALUE_REGEX = Regex("[A-Za-z0-9+/=_-]{16,}")
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
