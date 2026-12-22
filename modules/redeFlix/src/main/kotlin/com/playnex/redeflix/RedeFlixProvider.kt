package com.playnex.redeflix

import android.content.Context
import com.fasterxml.jackson.annotation.JsonProperty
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
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.nicehttp.NiceResponse
import com.playnex.CloudflareBypass
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

private const val PROVIDER_ID = "redeflix"
private const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
// Lista que junta várias abas do catálogo (ex.: "mix:filmes,series")
private const val MIX_PREFIX = "mix:"

private val FAST_TICKETS = Regex("fastLaunchTickets = (\\{[^;]*\\});")
private val RESOLVE_TICKET = Regex("playbackResolveTicket = \"([^\"]+)\"")
private val MOVIE_EMBED = Regex("movieEmbedUrl = \"([^\"]+)\"")
private val SERIE_EPISODE = Regex("/serie/\\d+/\\d+/\\d+")

/**
 * Provider RedeFlix para CloudStream.
 *
 * Duas partes do redeflixapi.my:
 *  - novelinhas: API pública (/api/reels.php) - lista, busca, detalhe e episódio (video_url)
 *  - filmes/séries/doramas/animes: catálogo /catalogo?tab=... (cards), detalhe /movies|/series/<slug>
 *    e player /filme/<tmdbId> ou /serie/<tmdbId>/<temporada>/<episódio>, resolvido por tickets
 *    (fastLaunchTickets/playbackResolveTicket -> playback-resolve.php -> playerkys -> MP4)
 *
 * O catálogo e o player exigem o cookie do site (RF_HUMAN), salvo pela tela de configurações
 * (helpers/cloudflare).
 */
class RedeFlixProvider : MainAPI() {
    override var mainUrl = "https://redeflixapi.my"
    override var name = "RedeFlix"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AsianDrama)

    override val mainPage = mainPageOf(
        "mix:filmes,series" to "Últimos Lançamentos",
        "filmes" to "Filmes",
        "series" to "Séries",
        "animes" to "Animes",
        "doramas" to "Doramas",
        "novelinhas" to "Novelinhas",
    )

    private val context: Context? get() = ProviderContext.context

    private suspend fun siteGet(url: String): NiceResponse {
        val res = app.get(url, headers = CloudflareBypass.headers(context, PROVIDER_ID))
        // Cookie expirado: limpa para resolver de novo nas configurações da extensão
        if (res.code == 403) CloudflareBypass.clear(context, PROVIDER_ID)
        return res
    }

    // --- home ---

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "novelinhas") {
            val res = reels(page)
            val items = res?.data.orEmpty().mapNotNull { it.toSearchResponse() }
            val perPage = res?.perPage ?: 24
            return newHomePageResponse(request.name, items, page * perPage < (res?.total ?: 0))
        }
        if (request.data.startsWith(MIX_PREFIX)) {
            val tabs = request.data.removePrefix(MIX_PREFIX).split(",").filter { it.isNotBlank() }
            // Lista mista por lançamento, para não repetir as listas de filmes/séries (que usam a ordem padrão "recentes")
            val lists = tabs.map { catalogItems("$mainUrl/catalogo?tab=$it&ordem=lancamento&p=$page") }
            // Intercala as abas, sem repetir o mesmo título
            val items = ArrayList<SearchResponse>()
            val seen = HashSet<String>()
            for (i in 0 until (lists.maxOfOrNull { it.size } ?: 0)) {
                for (list in lists) {
                    val item = list.getOrNull(i) ?: continue
                    if (seen.add(item.url)) items.add(item)
                }
            }
            return newHomePageResponse(request.name, items, lists.any { it.isNotEmpty() })
        }
        val items = catalogItems("$mainUrl/catalogo?tab=${request.data}&p=$page")
        return newHomePageResponse(request.name, items, items.isNotEmpty())
    }

    private suspend fun catalogItems(url: String): List<SearchResponse> {
        val doc = siteGet(url).document
        val seen = HashSet<String>()
        return doc.select("a.item-card").mapNotNull { card ->
            val href = card.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = card.selectFirst(".card-title")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val poster = card.selectFirst("img")?.attr("src")?.takeIf { it.isNotBlank() }
            val itemUrl = if (href.startsWith("http")) href else "$mainUrl$href"
            if (!seen.add(itemUrl)) return@mapNotNull null
            val badge = card.selectFirst(".card-badge-type")?.text().orEmpty()
            val type = if (badge.contains("filme", ignoreCase = true)) TvType.Movie else TvType.TvSeries
            newAnimeSearchResponse(title, itemUrl, type) {
                this.posterUrl = poster
            }
        }
    }

    // --- novelinhas ---

    private suspend fun reels(page: Int, query: String? = null): ReelsPage? {
        val q = if (query.isNullOrBlank()) "" else "&q=" + URLEncoder.encode(query, "UTF-8")
        val text = siteGet("$mainUrl/api/reels.php?action=list&page=$page$q").text
        return parseJson<ReelsPage>(text)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val novelinhas = reels(1, query)?.data.orEmpty().mapNotNull { it.toSearchResponse() }
        val catalogo = catalogItems("$mainUrl/catalogo?q=${URLEncoder.encode(query, "UTF-8")}")
        return novelinhas + catalogo
    }

    private fun Reel.toSearchResponse(): SearchResponse? {
        val reelId = id ?: return null
        val reelTitle = title ?: return null
        val audio = audioType.orEmpty()
        return newAnimeSearchResponse(reelTitle, "$mainUrl/reel/$reelId/1", TvType.TvSeries) {
            this.posterUrl = poster
            if (audio.isNotBlank()) {
                addDubStatus(
                    dubExist = audio.contains("dub", ignoreCase = true),
                    subExist = audio.contains("sub", ignoreCase = true) ||
                        !audio.contains("dub", ignoreCase = true),
                )
            }
        }
    }

    // --- detalhe ---

    override suspend fun load(url: String): LoadResponse? {
        if (url.contains("/reel/")) return loadReel(url)
        return loadCatalog(url)
    }

    private suspend fun loadReel(url: String): LoadResponse? {
        val reelId = url.substringAfter("/reel/").substringBefore('/').toIntOrNull() ?: return null
        val detail = parseJson<ReelDetail>(
            siteGet("$mainUrl/api/reels.php?action=detail&id=$reelId").text
        ) ?: return null
        val reel = detail.reel ?: return null
        val title = reel.title ?: reel.slug ?: return null

        val episodes = detail.episodes.orEmpty()
            .filter { (it.available ?: 1) != 0 }
            .mapNotNull { ep ->
                val number = ep.number ?: return@mapNotNull null
                newEpisode("$mainUrl/reel/$reelId/$number") {
                    this.name = ep.title
                    this.season = 1
                    this.episode = number
                }
            }
        if (episodes.isEmpty()) return null

        val audio = reel.audioType.orEmpty()
        return newAnimeLoadResponse(title, url, TvType.TvSeries) {
            this.posterUrl = reel.poster
            this.plot = reel.synopsis
            this.tags = reel.genres()
            if (audio.contains("dub", ignoreCase = true)) addEpisodes(DubStatus.Dubbed, episodes)
            if (audio.contains("sub", ignoreCase = true) ||
                !audio.contains("dub", ignoreCase = true)
            ) {
                addEpisodes(DubStatus.Subbed, episodes)
            }
        }
    }

    private suspend fun loadCatalog(url: String): LoadResponse? {
        val res = siteGet(url)
        val doc = res.document
        val raw = res.text
        val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
        val title = Regex("Assistir\\s+(.+?)\\s+Online", RegexOption.IGNORE_CASE)
            .find(ogTitle)?.groupValues?.get(1)?.trim()
            ?: ogTitle.ifBlank { return null }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")

        // Filme: a página aponta para o player /filme/<tmdbId>
        MOVIE_EMBED.find(raw)?.groupValues?.get(1)?.let { embed ->
            return newMovieLoadResponse(title, url, TvType.Movie, embed) {
                this.posterUrl = poster
                this.plot = plot
            }
        }

        // Série/dorama/anime: cada episódio tem um player /serie/<id>/<temporada>/<episódio>
        val episodeUrls = SERIE_EPISODE.findAll(raw).map { it.value }.distinct().toList()
        if (episodeUrls.isEmpty()) return null
        val episodes = episodeUrls.mapNotNull { ep ->
            val parts = ep.removePrefix("/serie/").split('/')
            val season = parts.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            val number = parts.getOrNull(2)?.toIntOrNull() ?: return@mapNotNull null
            newEpisode("$mainUrl$ep") {
                this.name = "T$season EP. $number"
                this.season = season
                this.episode = number
            }
        }
        if (episodes.isEmpty()) return null

        // O áudio aparece no título ("(Dublado)"/"(Legendado)"); sem marca, é legendado
        val dubbed = title.contains("dublado", ignoreCase = true)
        val subbed = title.contains("legendado", ignoreCase = true) || !dubbed
        return newAnimeLoadResponse(title, url, TvType.TvSeries) {
            this.posterUrl = poster
            this.plot = plot
            if (dubbed) addEpisodes(DubStatus.Dubbed, episodes)
            if (subbed) addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    // --- player ---

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // Novelinha: data = <mainUrl>/reel/<id>/<episódio>
        if (data.contains("/reel/")) return loadReelLinks(data, callback)

        // Catálogo: data = player /filme/<id> ou /serie/<id>/<t>/<e>
        val page = siteGet(data).text
        val fastTickets = FAST_TICKETS.find(page)?.let {
            runCatching { parseJson<Map<String, String>>(it.groupValues[1]) }.getOrNull()
        }.orEmpty()
        val resolveTicket = RESOLVE_TICKET.find(page)?.groupValues?.get(1)

        val server = if (!fastTickets["default"].isNullOrBlank()) "default" else "legendado"
        var launchTicket = fastTickets[server]
        if (launchTicket.isNullOrBlank() && resolveTicket != null) {
            val resolved = resolveTicket(resolveTicket, server)
            resolved?.url?.takeIf { it.startsWith("http") }?.let { direct ->
                callback.invoke(buildLink(direct))
                return true
            }
            launchTicket = resolved?.launchTicket
        }
        if (launchTicket.isNullOrBlank()) return false

        // O player do site resolve o ticket em /playerkys/source.php (JSON {url, subtitle})
        val stream = resolveSource(launchTicket) ?: return false
        val mediaUrl = stream.url?.takeIf { it.startsWith("http") } ?: return false
        callback.invoke(buildLink(mediaUrl))
        return true
    }

    private suspend fun resolveSource(ticket: String): ResolveResponse? = runCatching {
        val res = app.post(
            "$mainUrl/playerkys/source.php",
            headers = mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "X-Requested-With" to "RedeFlixPlayer",
                "Referer" to "$mainUrl/playerkys/player-shell.html",
            ) + CloudflareBypass.headers(context, PROVIDER_ID),
            requestBody = mapOf("ticket" to ticket).toJson()
                .toRequestBody("application/json".toMediaType()),
        )
        parseJson<ResolveResponse>(res.text)
    }.getOrNull()

    private suspend fun loadReelLinks(
        data: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val rest = data.substringAfter("/reel/")
        val reelId = rest.substringBefore('/').toIntOrNull() ?: return false
        val episode = rest.substringAfter('/').substringBefore('/').toIntOrNull() ?: return false
        val res = runCatching {
            parseJson<EpisodeResponse>(
                siteGet("$mainUrl/api/reels.php?action=episode&id=$reelId&ep=$episode").text
            )
        }.getOrNull() ?: return false
        val videoUrl = res.episode?.videoUrl ?: return false
        callback.invoke(buildLink(videoUrl))
        return true
    }

    private suspend fun buildLink(url: String): ExtractorLink =
        newExtractorLink(name, name, url) {
            this.referer = "$mainUrl/"
            this.quality = Qualities.Unknown.value
            this.type = if (url.contains(".m3u8", ignoreCase = true)) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
        }

    private suspend fun resolveTicket(ticket: String, server: String): ResolveResponse? {
        return runCatching {
            val body = mapOf("ticket" to ticket, "server" to server).toJson()
            val res = app.post(
                "$mainUrl/playback-resolve.php",
                headers = mapOf(
                    "Accept" to "application/json",
                    "Content-Type" to "application/json",
                    "X-Requested-With" to "RedeFlixPlayer",
                    "Referer" to "$mainUrl/",
                ) + CloudflareBypass.headers(context, PROVIDER_ID),
                requestBody = body.toRequestBody("application/json".toMediaType()),
            )
            parseJson<ResolveResponse>(res.text)
        }.getOrNull()
    }

    private fun Reel.genres(): List<String> =
        genresJson?.let { runCatching { parseJson<List<String>>(it) }.getOrNull() }.orEmpty()

    // --- modelos ---

    data class ReelsPage(
        @JsonProperty("page") val page: Int? = null,
        @JsonProperty("total") val total: Int? = null,
        @JsonProperty("per_page") val perPage: Int? = null,
        @JsonProperty("data") val data: List<Reel>? = null,
    )

    data class Reel(
        @JsonProperty("id") val id: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("synopsis") val synopsis: String? = null,
        @JsonProperty("audio_type") val audioType: String? = null,
        @JsonProperty("genres_json") val genresJson: String? = null,
        @JsonProperty("episode_count") val episodeCount: Int? = null,
    )

    data class ReelDetail(
        @JsonProperty("reel") val reel: Reel? = null,
        @JsonProperty("episodes") val episodes: List<ReelEpisode>? = null,
    )

    data class ReelEpisode(
        @JsonProperty("number") val number: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("is_premium") val isPremium: Int? = null,
        @JsonProperty("available") val available: Int? = null,
    )

    data class EpisodeResponse(
        @JsonProperty("reel_id") val reelId: Int? = null,
        @JsonProperty("episode") val episode: EpisodeVideo? = null,
    )

    data class EpisodeVideo(
        @JsonProperty("episode_number") val episodeNumber: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("video_url") val videoUrl: String? = null,
    )

    data class ResolveResponse(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("subtitle") val subtitle: String? = null,
        @JsonProperty("usePlayer") val usePlayer: Boolean? = null,
        @JsonProperty("launchTicket") val launchTicket: String? = null,
        @JsonProperty("nextTicket") val nextTicket: String? = null,
        @JsonProperty("subtitleTicket") val subtitleTicket: String? = null,
    )
}
