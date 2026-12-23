package com.playnex.animesonline

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import java.net.URLEncoder

/**
 * Provider Animes Online para CloudStream (animesonline.io, WordPress).
 *
 * Rotas:
 *  - catálogo/busca: /wp-json/wp/v2/anime?search=<termo>&page=N (REST API aberta)
 *  - título: /anime/<slug>/ com a lista de episódios (li[data-episode-id])
 *  - episódio: /<id>/ com iframe do host anidrive.click/token/<token>
 *
 * O player do AniDrive é JS ofuscado (atob + XOR) que monta um JW Player com fontes
 * googlevideo (Blogger). Por isso o link é capturado via WebViewResolver.
 */
class AnimesOnlineProvider : MainAPI() {
    override var mainUrl = "https://animesonline.io"
    override var name = "Animes Online"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.TvSeries, TvType.Movie)

    private val api = "$mainUrl/wp-json/wp/v2"
    private val iframeSrc = Regex("<iframe[^>]+src=\"([^\"]+)\"")
    private val anyNumber = Regex("\\d+")

    override val mainPage = mainPageOf(
        "recentes" to "Animes recentes",
    )

    private suspend fun wpAnimes(page: Int, query: String? = null): List<WpPost> {
        val q = if (query.isNullOrBlank()) "" else "&search=" + URLEncoder.encode(query, "UTF-8")
        val text = app.get("$api/anime?orderby=date&order=desc&per_page=20&page=$page$q").text
        return parseJson<List<WpPost>>(text).orEmpty()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = wpAnimes(page).mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(request, items, items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse>? =
        wpAnimes(1, query).mapNotNull { it.toSearchResponse() }

    private fun WpPost.toSearchResponse(): SearchResponse? {
        val postTitle = title?.rendered?.takeIf { it.isNotBlank() } ?: return null
        val link = link ?: return null
        return newAnimeSearchResponse(postTitle, link, TvType.Anime) { }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url).document
        val title = doc.selectFirst("h1.entry-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content") ?: return null
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")
        val tags = doc.select("a[href*=/genres/]").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()

        val episodes = doc.select("li[data-episode-id]").mapIndexedNotNull { index, li ->
            val href = li.selectFirst("a[href]")?.attr("href") ?: return@mapIndexedNotNull null
            // Último número do texto é o do episódio (ex.: "Yuru Camp 3 Dublado 12 Assistir")
            val number = anyNumber.findAll(li.text()).lastOrNull()?.value?.toIntOrNull()
            newEpisode(if (href.startsWith("http")) href else "$mainUrl$href") {
                this.name = number?.let { "Episódio $it" } ?: "Episódio ${index + 1}"
                this.season = 1
                this.episode = number
            }
        }
        if (episodes.isEmpty()) return null

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.plot = plot
            this.tags = tags
            // O áudio aparece no título ("Dublado"/"Legendado")
            val dubbed = !title.contains("Legendado", ignoreCase = true)
            addEpisodes(if (dubbed) DubStatus.Dubbed else DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodePage = app.get(data).text
        val iframe = iframeSrc.findAll(episodePage).map { it.groupValues[1] }
            .firstOrNull { it.contains("anidrive") } ?: return false

        // O player monta as fontes googlevideo em runtime: deixa a WebView executar e intercepta.
        val resolver = WebViewResolver(
            interceptUrl = Regex(""".*googlevideo\.com/videoplayback.*"""),
            useOkhttp = false,
        )
        val (finalRequest, _) = resolver.resolveUsingWebView(
            url = iframe,
            referer = data,
            requestCallBack = { it.url.toString().contains("googlevideo") },
        )
        val streamUrl = finalRequest?.url?.toString() ?: return false
        val userAgent = finalRequest?.header("User-Agent")

        callback.invoke(
            newExtractorLink(name, name, streamUrl) {
                this.referer = "$mainUrl/"
                this.quality = Qualities.Unknown.value
                this.type = ExtractorLinkType.VIDEO
                if (userAgent != null) this.headers = mapOf("User-Agent" to userAgent)
            }
        )
        return true
    }

    // --- modelos ---

    data class WpTitle(
        @JsonProperty("rendered") val rendered: String? = null,
    )

    data class WpPost(
        @JsonProperty("id") val id: Int? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("link") val link: String? = null,
        @JsonProperty("title") val title: WpTitle? = null,
    )
}
