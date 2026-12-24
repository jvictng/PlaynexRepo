package com.playnex.novelasflix

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

private const val BROWSER_UA =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"

private const val PLAYER_BASE = "https://novelascdn.link"

private const val NOVELAS_KEY = "novelas"
private const val LATEST_KEY = "ultimos"

private val NUMBER = Regex("\\d+")
private val EPISODE_HREF = Regex("-(\\d+)x(\\d+)/?$")
private val LOCATION_HREF = Regex("""location\.href\s*=\s*["']([^"']+)["']""")
private val DATA_PARAM = Regex("""[?&]data=([^&#"']+)""")

/**
 * Provider NovelasFlix (novelasflix.love) para CloudStream: novelas e doramas dublados/legendados.
 *
 * Rotas:
 *  - catálogo: /novelas?page=N (28 cards por página)
 *  - últimos episódios: / (cards com link /episodio/<slug>-<temp>x<ep>)
 *  - busca: /api/search?search=<termo>
 *  - título: /novela/<slug> (pôster, sinopse, temporadas e links dos episódios)
 *  - episódio: /episodio/... carrega iframe novelascdn.link/serie/<id>/<t>/<e>
 *
 * O player é todo HTTP, sem WebView: a página do iframe traz data-contentid
 * (episódio ativo); POST /api/options -> POST /api/players devolvem /video/<token>,
 * que redireciona para o player em outro host com ?data=<hash>. O HLS é montado em
 * https://<host>/hls/<hash>/master.txt e os segmentos exigem o Referer do player.
 */
class NovelasFlixProvider : MainAPI() {
    override var mainUrl = "https://novelasflix.love"
    override var name = "NovelasFlix"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.TvSeries)

    override val mainPage = mainPageOf(
        mainPage(NOVELAS_KEY, "Novelas"),
        mainPage(LATEST_KEY, "Últimos Episódios", horizontalImages = true),
    )

    private val pageHeaders = mapOf("User-Agent" to BROWSER_UA)
    private val apiHeaders = mapOf("User-Agent" to BROWSER_UA, "Accept" to "application/json")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (items, hasNext) = when (request.data) {
            LATEST_KEY -> (if (page > 1) emptyList() else latestEpisodes()) to false
            else -> novelasPage(page)
        }
        return newHomePageResponse(request, items, hasNext = hasNext)
    }

    private suspend fun novelasPage(page: Int): Pair<List<SearchResponse>, Boolean> {
        val doc = app.get("$mainUrl/novelas?page=$page", headers = pageHeaders).document
        val items = doc.select("article.article-fade-in").mapNotNull { it.toCard() }
        val hasNext = doc.selectFirst("a.pagination-btn[aria-label=\"Próxima\"]") != null
        return items to hasNext
    }

    private suspend fun latestEpisodes(): List<SearchResponse> {
        val doc = app.get(mainUrl, headers = pageHeaders).document
        return doc.select("article").mapNotNull { it.toEpisodeCard() }
    }

    private fun Element.toCard(): SearchResponse? {
        val anchor = selectFirst("a[href*='/novela/']") ?: return null
        val href = fixUrl(anchor.attr("href"))
        val altTitle = selectFirst("img[data-src]")?.attr("alt")
            ?.removePrefix("Capa do item ")?.trim()
        val title = selectFirst("div.data h3")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: altTitle?.takeIf { it.isNotBlank() }
            ?: return null
        val poster = selectFirst("img[data-src]")?.attr("data-src")?.takeIf { it.isNotBlank() }
        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            this.posterUrl = poster
        }
    }

    private fun Element.toEpisodeCard(): SearchResponse? {
        val anchor = selectFirst("a[href*='/episodio/']") ?: return null
        val href = fixUrl(anchor.attr("href"))
        val seriesTitle = selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: selectFirst("img[data-src]")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val episodeLabel = selectFirst("h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
        val cardName = if (episodeLabel != null) "$seriesTitle — $episodeLabel" else seriesTitle
        val poster = selectFirst("img[data-src]")?.attr("data-src")?.takeIf { it.isNotBlank() }
        return newTvSeriesSearchResponse(cardName, href, TvType.TvSeries) {
            this.posterUrl = poster
        }
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val term = URLEncoder.encode(query, "UTF-8")
        val res = app.get("$mainUrl/api/search?search=$term", headers = apiHeaders)
        val items = runCatching { parseJson<SearchApiResponse>(res.text) }.getOrNull()?.data.orEmpty()
        return items.mapNotNull { it.toSearchResponse() }
    }

    private fun SearchItem.toSearchResponse(): SearchResponse? {
        val cardTitle = title?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val href = url?.trim()?.takeIf { it.startsWith("http") }
            ?: slug?.trim()?.takeIf { it.isNotBlank() }?.let { "$mainUrl/novela/$it" }
            ?: return null
        return newTvSeriesSearchResponse(cardTitle, href, TvType.TvSeries) {
            this.posterUrl = poster?.takeIf { it.isNotBlank() }
            this.id = id
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = if (url.contains("/episodio/")) {
            val episodeDoc = app.get(url, headers = pageHeaders).document
            val seriesHref = episodeDoc.select("a[href*='/novela/']").map { it.attr("href").trim() }
                .firstOrNull { it.isNotBlank() } ?: return null
            fixUrl(seriesHref)
        } else {
            url
        }
        val doc = app.get(pageUrl, headers = pageHeaders).document
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore("|")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val plot = doc.selectFirst("p.sinopse")?.text()?.trim()?.takeIf { it.isNotBlank() }
        val poster = doc.selectFirst("img[data-src*='/posters/original/']")?.attr("data-src")
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
        val background = doc.selectFirst("img[data-src*='/backgrounds/original/']")?.attr("data-src")
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("img[data-src*='/backgrounds/']")?.attr("data-src")?.takeIf { it.isNotBlank() }
        val episodes = parseEpisodes(doc, background)
        return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = background
            this.plot = plot
        }
    }

    private fun parseEpisodes(doc: Document, background: String?) =
        doc.select("a.episodio[href]").mapNotNull { a ->
            val href = a.attr("href").trim().takeIf { it.isNotBlank() }?.let { fixUrl(it) }
                ?: return@mapNotNull null
            val number = a.attr("data-epi-num").toIntOrNull()
                ?: NUMBER.find(a.selectFirst("h3")?.text().orEmpty())?.value?.toIntOrNull()
                ?: EPISODE_HREF.find(href)?.groupValues?.get(2)?.toIntOrNull()
            val name = a.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: number?.let { "Episódio $it" }
                ?: a.attr("data-title").trim().takeIf { it.isNotBlank() }
                ?: "Episódio"
            val panel = a.closest(".season-panel")
            val season = panel?.attr("data-season")?.toIntOrNull()
                ?: panel?.id()?.substringAfterLast("-")?.toIntOrNull()
                ?: EPISODE_HREF.find(href)?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(href) {
                this.name = name
                this.episode = number
                this.season = season
                this.posterUrl = background
            }
        }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val (host, hash) = runCatching { resolveSource(data) }.getOrNull() ?: return false
        val masterUrl = "https://$host/hls/$hash/master.txt"
        callback.invoke(
            newExtractorLink(name, name, masterUrl, type = ExtractorLinkType.M3U8) {
                this.referer = "https://$host/"
                this.quality = Qualities.Unknown.value
                this.headers = mapOf("Accept" to "*/*", "User-Agent" to BROWSER_UA)
            }
        )
        return true
    }

    private suspend fun resolveSource(data: String): Pair<String, String>? {
        val episodeDoc = app.get(data, headers = pageHeaders).document
        val iframeUrl = episodeDoc.select("iframe[src]").map { it.attr("src").trim() }
            .firstOrNull { it.isNotBlank() && (it.contains("novelascdn") || it.contains("/serie/")) }
            ?.let { if (it.startsWith("//")) "https:$it" else it }
            ?: return null

        val iframeDoc = app.get(
            iframeUrl,
            headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to data),
        ).document
        val contentId = iframeDoc.selectFirst(".episodeOption.active[data-contentid]")
            ?.attr("data-contentid")?.trim()?.toIntOrNull() ?: return null

        val playerHeaders = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "Referer" to iframeUrl,
        )
        val optionsBody = """{"content_id":$contentId,"content_type":2}"""
        val optionsText = app.post(
            "$PLAYER_BASE/api/options",
            headers = playerHeaders,
            requestBody = optionsBody.toRequestBody("application/json".toMediaType()),
        ).text
        val videoId = runCatching { parseJson<OptionsResponse>(optionsText) }.getOrNull()
            ?.options?.firstNotNullOfOrNull { it.id } ?: return null

        val playersBody = """{"content_info":$contentId,"content_type":"2","video_id":$videoId}"""
        val playersText = app.post(
            "$PLAYER_BASE/api/players",
            headers = playerHeaders,
            requestBody = playersBody.toRequestBody("application/json".toMediaType()),
        ).text
        val videoUrl = runCatching { parseJson<PlayersResponse>(playersText) }.getOrNull()
            ?.videoUrl?.trim()?.takeIf { it.startsWith("http") } ?: return null

        val playerHtml = app.get(
            videoUrl,
            headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to iframeUrl),
        ).text
        val playerUrl = LOCATION_HREF.find(playerHtml)?.groupValues?.get(1)
            ?.replace("\\/", "/")?.trim()?.takeIf { it.startsWith("http") } ?: return null
        val host = playerUrl.substringAfter("://").substringBefore("/")
            .substringBefore("?").substringBefore("#")
        if (host.isBlank()) return null
        val hash = DATA_PARAM.find(playerUrl)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null
        return host to hash
    }

    // --- modelos ---

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SearchApiResponse(
        @JsonProperty("response") val response: Boolean? = null,
        @JsonProperty("data") val data: List<SearchItem>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SearchItem(
        @JsonProperty("id") val id: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("sinopse") val sinopse: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class OptionsResponse(
        @JsonProperty("options") val options: List<Option>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Option(
        @JsonProperty("ID") val id: Int? = null,
        @JsonProperty("type") val type: Int? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PlayersResponse(
        @JsonProperty("video_url") val videoUrl: String? = null,
    )
}
