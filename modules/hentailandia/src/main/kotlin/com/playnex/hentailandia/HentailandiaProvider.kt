package com.playnex.hentailandia

import android.net.Uri
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.playnex.BloggerResolver
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import org.jsoup.nodes.Element

private const val TAG = "Hentailandia"
private const val HOME_PREFIX = "home:"
// Idioma (não é gênero): já aparece no nome do título e nos selos DUB/LEG
private val HIDDEN_GENRES = setOf("dublado", "legendado")


/**
 * Provider HentaiLândia para CloudStream (site próprio, mesma base do Sushi Animes).
 *
 * Fontes do site (hentailandia.com.br):
 *  - listas: /hentais (cards div.list-movie)
 *  - busca: POST /search (_ACTION=search, _TOKEN, q)
 *  - título: /hentai/<slug>-<id> com JSON-LD (nome, capa, sinopse, episódios)
 *  - player: página do episódio -> data-embed -> POST /ajax/embed -> iframe/Blogger
 */
class HentailandiaProvider : MainAPI() {
    override var mainUrl = "https://hentailandia.com.br"
    override var name = "HentaiLândia"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.NSFW)

    override val mainPage = mainPageOf(
        "home:Em alta no momento" to "Em alta no momento",
        "home:Mais assistidos" to "Mais assistidos",
        "hentais" to "Hentais mais recentes",
    )

    // --- regex do site ---

    private val tokenInput = Regex("name=\"_TOKEN\" value=\"([^\"]+)\"")
    private val embedId = Regex("data-embed=\"([^\"]+)\"")
    private val iframeSrc = Regex("<iframe[^>]+src=\"([^\"]+)\"")
    private val srcdocAttr = Regex("<iframe[^>]+srcdoc=\"([\\s\\S]*?)\"[^>]*>")
    private val videoSrc = Regex("<(?:video|source)[^>]+src=\"([^\"]+)\"")
    private val playerEmbed = Regex("(?:var\\s+|window\\.)playerEmbed\\s*=\\s*[\"']([^\"']+)")
    private val jwFile = Regex("file\\s*:\\s*[\"']([^\"']+)")
    private val m3u8Url = Regex("https?://[^\"'\\\\\\s;]+\\.m3u8[^\"'\\\\\\s;]*")

    // --- home e busca ---

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // Seções da home do site: cada lista tem seu bloco na página inicial
        if (request.data.startsWith(HOME_PREFIX)) {
            val title = request.data.removePrefix(HOME_PREFIX)
            val doc = app.get("$mainUrl/").document
            val section = doc.select("div.app-section").firstOrNull {
                it.selectFirst(".app-heading")?.text()?.contains(title, ignoreCase = true) == true
            }
            val items = section?.let { cardItems(it) }.orEmpty()
            return newHomePageResponse(request.name, items, false)
        }
        val doc = app.get("$mainUrl/${request.data}?page=$page").document
        val items = cardItems(doc)
        return newHomePageResponse(request.name, items, items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        // A busca do site é POST com o _TOKEN da sessão
        val token = tokenInput.find(app.get("$mainUrl/").text)?.groupValues?.get(1) ?: return emptyList()
        val res = app.post(
            "$mainUrl/search",
            data = mapOf("_ACTION" to "search", "_TOKEN" to token, "q" to query),
            headers = mapOf("Referer" to "$mainUrl/"),
        )
        return cardItems(res.document)
    }

    /** Cards das listagens (div.list-movie ou a.list-trend). */
    /** Idioma pelo texto: DUB = dublado, LEG = legendado. */
    private fun PropertyLd.isAudio() =
        name.orEmpty().trim().lowercase().replace("á", "a") == "audio"

    private fun isDub(text: String?) = text?.contains("dublado", ignoreCase = true) == true

    private fun isSub(text: String?) =
        text?.contains("legendado", ignoreCase = true) == true || !isDub(text)

    private fun cardItems(root: Element): List<SearchResponse> {
        val cards = root.select("div.list-movie").ifEmpty { root.select("a.list-trend") }
        // A busca mostra o mesmo título em abas diferentes (Filmes, Animes...): não repetir
        val seen = HashSet<String>()
        return cards.mapNotNull { card ->
            val link = card.selectFirst("a.list-media")
                ?: card.takeIf { it.tagName() == "a" }
                ?: card.selectFirst("a[href]")
                ?: return@mapNotNull null
            val href = link.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            // Mangá não toca no CloudStream (não há leitor): fora das listas e da busca
            if (href.contains("/manga/")) return@mapNotNull null
            val title = (card.selectFirst(".list-caption a")?.text() ?: card.selectFirst(".list-title")?.text())
                ?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val poster = card.selectFirst(".media-cover")?.attr("data-src")?.takeIf { it.isNotBlank() }
            val itemUrl = if (href.startsWith("http")) href else "$mainUrl$href"
            if (!seen.add(itemUrl)) return@mapNotNull null
            newAnimeSearchResponse(title, itemUrl, TvType.NSFW) {
                this.posterUrl = poster
                // Título sem marca de áudio é legendado, como no Sushi
                addDubStatus(dubExist = isDub(title), subExist = isSub(title))
            }
        }
    }

    // --- título ---

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url).document
        val ld = doc.selectFirst("script[type=application/ld+json]")?.data() ?: return null
        val anime = parseJson<AnimeLd>(ld) ?: return null
        val title = anime.name ?: return null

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

        val single = episodes.singleOrNull()
        if (single != null && (single.name ?: "").startsWith("Filme", ignoreCase = true)) {
            return newMovieLoadResponse(title, url, TvType.NSFW, single.data) {
                this.posterUrl = anime.image
                this.plot = anime.description
            }
        }

        // Idioma do título: o campo Áudio (additionalProperty) é a fonte oficial; o nome é fallback
        val audio = anime.additionalProperty.orEmpty().firstOrNull { it.isAudio() }?.value
        val langText = audio?.takeIf { it.isNotBlank() } ?: anime.name.orEmpty()
        return newAnimeLoadResponse(title, url, TvType.NSFW) {
            this.posterUrl = anime.image
            this.plot = anime.description
            // Dublado/Legendado é idioma, não gênero
            this.tags = anime.genre.orEmpty().filterNot { it.trim().lowercase() in HIDDEN_GENRES }
            // Os episódios trazem as fontes de cada idioma; o status só organiza a lista
            if (isDub(langText)) addEpisodes(DubStatus.Dubbed, episodes)
            if (isSub(langText)) addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    // --- player ---

    private data class FoundVideo(val url: String, val source: String)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodeUrl = data
        val page = app.get(episodeUrl).text
        val token = tokenInput.find(page)?.groupValues?.get(1) ?: return false

        var found = false
        // Os embeds podem repetir a mesma fonte (ex.: "Mobile" e "FullHD / HLS" com o mesmo token)
        val emitted = HashSet<String>()
        val resolvedBlogger = HashSet<String>()
        val embeds = embedId.findAll(page).map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }.distinct()
        for (embed in embeds) {
            val embedHtml = runCatching {
                app.post(
                    "$mainUrl/ajax/embed",
                    data = mapOf("id" to embed, "_TOKEN" to token),
                    headers = mapOf("X-CSRF-TOKEN" to token, "Referer" to episodeUrl),
                ).text
            }.onFailure { Log.w(TAG, "embed $embed: ${it.message}") }.getOrNull() ?: continue

            val direct = extractDirectSource(embedHtml)
            if (direct != null) {
                found = true
                if (emitted.add(direct.url)) {
                    callback.invoke(buildLink("$name - ${direct.source}", direct.url, 0))
                }
                continue
            }
            val bloggerUrl = extractBloggerUrl(embedHtml)
            if (bloggerUrl != null) {
                // Mesmo token em embeds diferentes: resolve uma vez
                val token = BloggerResolver.tokenOf(bloggerUrl) ?: bloggerUrl
                if (!resolvedBlogger.add(token)) continue
                for (stream in BloggerResolver.resolve(bloggerUrl, "$mainUrl/")) {
                    found = true
                    if (!emitted.add(stream.url)) continue
                    // mesma User-Agent que resolveu o token, como no plugin
                    callback.invoke(
                        buildLink(
                            "$name - Blogger",
                            stream.url,
                            stream.quality,
                            headers = mapOf("User-Agent" to BloggerResolver.DESKTOP_UA, "Referer" to bloggerUrl),
                        )
                    )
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

    /** Fonte direta no HTML do embed (srcdoc, video, playerEmbed, JW Player ou m3u8). */
    private fun extractDirectSource(rawHtml: String): FoundVideo? {
        // O srcdoc é extraído antes de desescapar (as aspas internas viram &quot; no atributo)
        val srcdoc = srcdocAttr.find(rawHtml)?.groupValues?.get(1)
        val inner = if (srcdoc != null) unescapeHtml(srcdoc) else unescapeHtml(rawHtml)
        videoSrc.find(inner)?.groupValues?.get(1)?.let { return FoundVideo(it, "Direct") }
        playerEmbed.find(inner)?.groupValues?.get(1)?.let { return FoundVideo(it.replace("\\/", "/"), "Direct") }
        jwFile.find(inner)?.groupValues?.get(1)?.let { return FoundVideo(it.replace("\\/", "/"), "Direct") }
        m3u8Url.find(inner)?.value?.let { return FoundVideo(it, "HLS") }
        return null
    }

    /** URL do player Blogger embutida no iframe. */
    private fun extractBloggerUrl(rawHtml: String): String? {
        val html = unescapeHtml(rawHtml)
        iframeSrc.find(html)?.groupValues?.get(1)?.let { raw ->
            val absolute = if (raw.startsWith("http")) raw else "$mainUrl$raw"
            // O iframe pode embrulhar o player (ex.: playsus.online/api/watch?src=<blogger>)
            val inner = Uri.parse(absolute).getQueryParameter("src") ?: absolute
            if (inner.contains("blogger.com")) return inner
        }
        BloggerResolver.tokenOf(html)?.let { return "https://www.blogger.com/video.g?token=$it" }
        return null
    }


    private fun unescapeHtml(text: String): String =
        text.replace("&quot;", "\"").replace("&#039;", "'").replace("&#39;", "'").replace("&amp;", "&")

    // --- modelos ---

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
