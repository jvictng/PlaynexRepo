package com.playnex.sushianimes

import android.net.Uri
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.playnex.BloggerResolver
import com.lagradost.nicehttp.NiceResponse
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import java.net.URLEncoder

private const val TAG = "SushiAnimes"
private const val ADULT_GATE = "id=\"adultGate\""
// Idioma (não é gênero): já aparece no nome do título e nos selos DUB/LEG
private val HIDDEN_GENRES = setOf("dublado", "legendado")


/**
 * Provider Sushi Animes para CloudStream.
 *
 * Fontes do site (sushianimes.com.br):
 *  - home: HTML com seções + /ajax/trendingNow (JSON)
 *  - busca: /search/<termo> (cards com a.list-title)
 *  - anime: /anime/<slug>-<id> com JSON-LD (nome, capa, sinopse, gêneros e episódios)
 */
class SushiAnimesProvider : MainAPI() {
    override var mainUrl = "https://sushianimes.com.br"
    override var name = "SushiAnimes"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "trending" to "Em Alta - Top 5",
        "trends" to "Mais assistidos",
        "filmes" to "Filmes mais recentes",
        "animes" to "Animes mais recentes",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = when (request.data) {
            "trending" -> trendingItems()
            "trends" -> listItems("$mainUrl/trends", 1, paginated = false)
            else -> listItems("$mainUrl/${request.data}", page)
        }
        val hasNext = request.data != "trending" && request.data != "trends" && items.isNotEmpty()
        return newHomePageResponse(request.name, items, hasNext)
    }

    /** Seção "Em Alta" da home: /ajax/trendingNow (JSON), sem paginação. */
    private suspend fun trendingItems(): List<SearchResponse> {
        val res = siteGet(
            "$mainUrl/ajax/trendingNow?limit=5",
            headers = mapOf("Accept" to "application/json"),
        ).text
        return parseJson<TrendingResponse>(res)?.data.orEmpty().mapNotNull { item ->
            val title = item.title ?: return@mapNotNull null
            val url = item.url ?: return@mapNotNull null
            newAnimeSearchResponse(title, url, TvType.Anime) {
                this.posterUrl = item.image
                // DUAL entra nos dois selos
                addDubStatus(dubExist = isDub(title), subExist = isSub(title))
            }
        }
    }

    /** Idioma pelo texto do título/gênero: DUB = dublado, LEG = legendado (padrão), DUAL = os dois. */
    private fun PropertyLd.isAudio() =
        name.orEmpty().trim().lowercase().replace("á", "a") == "audio"

    private fun isDub(text: String?) = text?.contains("dublado", ignoreCase = true) == true

    private fun isSub(text: String?) =
        text?.contains("legendado", ignoreCase = true) == true || !isDub(text)

    /** Páginas de listagem do site: div.list-movie (/animes, /filmes) ou a.list-trend (/trends). */
    private suspend fun listItems(url: String, page: Int, paginated: Boolean = true): List<SearchResponse> {
        val doc = siteGet(if (paginated) "$url?page=$page" else url).document
        val cards = doc.select("div.list-movie").ifEmpty { doc.select("a.list-trend") }
        return cards.mapNotNull { card ->
            val link = card.selectFirst("a.list-media")
                ?: card.takeIf { it.tagName() == "a" }
                ?: card.selectFirst("a[href]")
                ?: return@mapNotNull null
            val href = link.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = (card.selectFirst(".list-caption a")?.text() ?: card.selectFirst(".list-title")?.text())
                ?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val poster = card.selectFirst(".media-cover")?.attr("data-src")?.takeIf { it.isNotBlank() }
            val itemUrl = normalizeItemUrl(if (href.startsWith("http")) href else "$mainUrl$href")
            newAnimeSearchResponse(title, itemUrl, TvType.Anime) {
                this.posterUrl = poster
                // DUAL entra nos dois selos
                addDubStatus(dubExist = isDub(title), subExist = isSub(title))
            }
        }
    }

    /** Link de episódio (...-1-season-2-episode) vira o do anime (...-1130). */
    private fun normalizeItemUrl(url: String): String = url.replace(episodeSuffix, "")

    override suspend fun search(query: String): List<SearchResponse>? {
        // A busca usa os mesmos cards das listas (div.list-movie), com capa
        return listItems("$mainUrl/search/${URLEncoder.encode(query, "UTF-8")}", 1, paginated = false)
    }

    override suspend fun load(url: String): LoadResponse? {
        // A página /assistir/<slug> (do catálogo de filmes) não tem player; o filme fica em /filme/<slug>
        val pageUrl = url.replace("/assistir/", "/filme/")
        val doc = siteGet(pageUrl).document
        val ld = doc.selectFirst("script[type=application/ld+json]")?.data() ?: return null
        val anime = parseJson<AnimeLd>(ld) ?: return null
        val title = anime.name ?: return null

        if (anime.schemaType?.toString()?.contains("Movie") == true) {
            return newMovieLoadResponse(title, url, TvType.Movie, pageUrl) {
                this.posterUrl = anime.image
                this.plot = anime.description
                this.tags = anime.genre.orEmpty().filterNot { it.trim().lowercase() in HIDDEN_GENRES }
            }
        }

        val episodes = anime.containsSeason.orEmpty().flatMap { season ->
            val seasonNumber = season.seasonNumber?.toIntOrNull() ?: 1
            season.episode.orEmpty().mapNotNull { ep ->
                val epUrl = ep.url ?: return@mapNotNull null
                newEpisode(epUrl) {
                    this.name = ep.name
                    this.season = seasonNumber
                    this.episode = ep.episodeNumber?.toIntOrNull()
                }
            }
        }
        if (episodes.isEmpty()) return null

        // Idioma do título: o campo Áudio (additionalProperty) é a fonte oficial; nome/gêneros são fallback
        val audio = anime.additionalProperty.orEmpty().firstOrNull { it.isAudio() }?.value
        val langText = audio?.takeIf { it.isNotBlank() }
            ?: (anime.name.orEmpty() + " " + anime.genre.orEmpty().joinToString(" "))
        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = anime.image
            this.plot = anime.description
            this.tags = anime.genre.orEmpty().filterNot { it.trim().lowercase() in HIDDEN_GENRES }
            // Os episódios trazem as fontes de cada idioma; o status só organiza a lista
            if (isDub(langText)) addEpisodes(DubStatus.Dubbed, episodes)
            if (isSub(langText)) addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    // Sessão do site (PHPSESSID etc.): o +18 confirmado vale para as próximas requisições
    private val sessionCookies = mutableMapOf<String, String>()

    private suspend fun siteGet(url: String, headers: Map<String, String> = emptyMap()): NiceResponse {
        val res = app.get(url, headers = headers, cookies = sessionCookies)
        sessionCookies.putAll(res.cookies)
        return res
    }

    private suspend fun sitePost(
        url: String,
        data: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
    ): NiceResponse {
        val res = app.post(url, data = data, headers = headers, cookies = sessionCookies)
        sessionCookies.putAll(res.cookies)
        return res
    }

    private val csrfMeta = Regex("<meta[^>]+name=\"csrf-token\"[^>]+content=\"([^\"]+)\"")
    private val gateToken = Regex("var\\s+token\\s*=\\s*\"([^\"]+)\"")
    private val embedId = Regex("data-embed=\"([^\"]+)\"")
    private val iframeSrc = Regex("<iframe[^>]+src=\"([^\"]+)\"")
    private val srcdocAttr = Regex("<iframe[^>]+srcdoc=\"([\\s\\S]*?)\"[^>]*>")
    private val videoSrc = Regex("<(?:video|source)[^>]+src=\"([^\"]+)\"")
    private val playerEmbed = Regex("(?:var\\s+|window\\.)playerEmbed\\s*=\\s*[\"']([^\"']+)")
    private val jwFile = Regex("file\\s*:\\s*[\"']([^\"']+)")
    private val m3u8Url = Regex("https?://[^\"'\\\\\\s;]+\\.m3u8[^\"'\\\\\\s;]*")
    private val episodeSuffix = Regex("-\\d+-season-\\d+-episode$")

    private data class FoundVideo(val url: String, val source: String)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodeUrl = data
        val html = getEpisodePage(episodeUrl) ?: return false
        val csrf = csrfMeta.find(html)?.groupValues?.get(1) ?: return false

        var found = false
        val embeds = embedId.findAll(html).map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }.distinct()
        for (embed in embeds) {
            val embedHtml = runCatching {
                sitePost(
                    "$mainUrl/ajax/embed",
                    data = mapOf("id" to embed, "_TOKEN" to csrf),
                    headers = mapOf("X-CSRF-TOKEN" to csrf, "Referer" to episodeUrl),
                ).text
            }.onFailure { Log.w(TAG, "embed $embed: ${it.message}") }.getOrNull() ?: continue

            val direct = extractDirectSource(embedHtml)
            if (direct != null) {
                callback.invoke(buildLink("$name - ${direct.source}", direct.url, 0))
                found = true
                continue
            }
            val bloggerUrl = extractBloggerUrl(embedHtml)
            if (bloggerUrl != null) {
                for (stream in BloggerResolver.resolve(bloggerUrl, "$mainUrl/")) {
                    // a qualidade aparece uma vez só (o CloudStream mostra o campo quality ao lado do nome)
                    // mesma User-Agent que resolveu o token, como no plugin
                    callback.invoke(
                        buildLink(
                            "$name - Blogger",
                            stream.url,
                            stream.quality,
                            headers = mapOf("User-Agent" to BloggerResolver.DESKTOP_UA, "Referer" to bloggerUrl),
                        )
                    )
                    found = true
                }
            }
        }
        return found
    }

    private suspend fun buildLink(
        linkName: String,
        url: String,
        quality: Int,
        headers: Map<String, String> = mapOf(
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl,
            "User-Agent" to "Mozilla/5.0",
        ),
    ): ExtractorLink =
        newExtractorLink(name, linkName, url) {
            this.referer = "$mainUrl/"
            this.quality = if (quality > 0) quality else Qualities.Unknown.value
            this.headers = headers
            this.type = if (url.contains(".m3u8", ignoreCase = true)) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
        }

    /** Página do episódio. Se o portão +18 aparecer, confirma como convidado (nativo) e recarrega. */
    private suspend fun getEpisodePage(url: String): String? {
        val html = siteGet(url).text
        if (!html.contains(ADULT_GATE)) return html
        val token = gateToken.find(html.substringAfter(ADULT_GATE, ""))?.groupValues?.get(1)
            ?: csrfMeta.find(html)?.groupValues?.get(1) ?: return null
        sitePost(
            "$mainUrl/ajax/ageverify",
            data = mapOf("mode" to "guest_adult", "_TOKEN" to token),
            headers = mapOf("Referer" to url),
        )
        return siteGet(url, headers = mapOf("Cache-Control" to "no-cache")).text
    }

    /** Fonte direta no HTML do embed (srcdoc, video, playerEmbed, JW Player ou m3u8). */
    private fun extractDirectSource(rawHtml: String): FoundVideo? {
        // O embed pode vir como <iframe srcdoc="...html do player...">: analisa só o conteúdo do srcdoc,
        // extraído antes de desescapar (as aspas internas viram &quot; no atributo).
        val srcdoc = srcdocAttr.find(rawHtml)?.groupValues?.get(1)
        val html = unescapeHtml(rawHtml)
        val inner = if (srcdoc != null) unescapeHtml(srcdoc) else html
        videoSrc.find(inner)?.groupValues?.get(1)?.let { return FoundVideo(it, "Direct") }
        playerEmbed.find(inner)?.groupValues?.get(1)?.let { return FoundVideo(it.replace("\\/", "/"), "Direct") }
        jwFile.find(inner)?.groupValues?.get(1)?.let { return FoundVideo(it.replace("\\/", "/"), "Direct") }
        m3u8Url.find(inner)?.value?.let { return FoundVideo(it, "HLS") }
        return null
    }

    /** URL do player Blogger embutida no iframe (ex.: playsus.online/api/watch?src=<blogger>). */
    private fun extractBloggerUrl(rawHtml: String): String? {
        val html = unescapeHtml(rawHtml)
        iframeSrc.find(html)?.groupValues?.get(1)?.let { raw ->
            val resolved = resolveIframeSrc(raw)
            if (resolved.contains("blogger.com")) return resolved
        }
        BloggerResolver.tokenOf(html)?.let { return "https://www.blogger.com/video.g?token=$it" }
        return null
    }


    /** O iframe pode embrulhar o player: pega o parâmetro src (ex.: playsus.online/api/watch?src=...). */
    private fun resolveIframeSrc(raw: String): String {
        val absolute = if (raw.startsWith("http")) raw else "$mainUrl$raw"
        return Uri.parse(absolute).getQueryParameter("src") ?: absolute
    }

    private fun unescapeHtml(text: String): String =
        text.replace("&quot;", "\"").replace("&#039;", "'").replace("&#39;", "'").replace("&amp;", "&")

    data class TrendingResponse(
        @JsonProperty("data") val data: List<TrendingItem>? = null,
    )

    data class TrendingItem(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("image") val image: String? = null,
    )

    data class AnimeLd(
        @JsonProperty("@type") val schemaType: Any? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("image") val image: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("genre") val genre: List<String>? = null,
        @JsonProperty("containsSeason") val containsSeason: List<SeasonLd>? = null,
        @JsonProperty("additionalProperty") val additionalProperty: List<PropertyLd>? = null,
    )

    data class PropertyLd(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("value") val value: String? = null,
    )

    data class SeasonLd(
        @JsonProperty("seasonNumber") val seasonNumber: String? = null,
        @JsonProperty("episode") val episode: List<EpisodeLd>? = null,
    )

    data class EpisodeLd(
        @JsonProperty("episodeNumber") val episodeNumber: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("url") val url: String? = null,
    )
}
