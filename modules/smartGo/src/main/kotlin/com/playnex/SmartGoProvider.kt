package com.playnex

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import okhttp3.Interceptor
import java.util.*
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import android.util.Base64

/**
 * Provider Smart Go para CloudStream (plataforma contenthub, a mesma do Dramas Love).
 *
 * Fluxo:
 *  getMainPage / search → load (série: seasons/episodes; filme: direto)
 *  → loadLinks (player/episode ou player/movie → playlist JSON)
 *  getVideoInterceptor (contenthub) converte a playlist em m3u8 e descriptografa os segmentos sr-tpl → MPEG-TS
 */
private const val TOP10_DATA = "home:top10"
private const val TOP10_TITLE = "TOP 10 DE HOJE"

// Lista que junta vários tipos (ex.: "mix:series,doramas"), como algumas seções do app
private const val MIX_PREFIX = "mix:"
private const val HOME_CACHE_MS = 60_000L

// Categorias internas do app que a API devolve como gênero; não viram tag (em minúsculas)
private val HIDDEN_GENRES = setOf("em alta", "lançamentos", "pedidos atendidos", "dorama", "doramas", "tokusatsus", "anime chines (ona)")

class SmartGoProvider : MainAPI() {

    override var name = "SmartGo"
    override var mainUrl = "https://smartgooficial.dev"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val mainPage = mainPageOf(
        TOP10_DATA to "Top 10 de Hoje",
        "genre/1" to "Lançamentos",
        "genre/3" to "Em Alta",
        "mix:series,doramas" to "Séries",
        "posts?type=filmes&query=&sort=date&order=desc" to "Filmes",
        "posts?type=animes&query=&sort=date&order=desc" to "Animes",
    )
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private val apiBase = "$mainUrl/api/"
    private val appKey = "6u8EDQFv7c26lsyi" // AES-128-ECB, chave do conteúdo (libmedia3.so)
    private val ua = "com.appplayysmartt-Mobile/smart-go-2.3 (Android ${android.os.Build.VERSION.SDK_INT})"
    private val appVersion = "smart-go-2.3"
    private val appVersionCode = "23"

    private val deviceId: String by lazy {
        // Estável por sessão; em produção pode persistir
        UUID.randomUUID().toString().replace("-", "").take(16)
    }

    // Cache curto da home: as listas da página 1 leem as mesmas seções
    private var homeCache: HomeResponse? = null
    private var homeCacheAt = 0L

    // -------------------------------------------------------------------------
    // Headers / X-App-Data
    // -------------------------------------------------------------------------

    private fun buildAppData(): String {
        val payload = mapOf(
            "X-App-Storage-Total" to "64000000000",
            "X-App-Storage-Livre" to "32000000000",
            "X-App-User-Agent" to ua,
            "X-App-Package-Name" to "com.appplayysmartt",
            "X-App-Type" to "smartgo",
            "X-App-Variant" to "store",
            "X-App-New-Ui" to "v1",
            "X-App-Debug" to "false",
            "X-App-Device-Id" to deviceId,
            "X-App-Country-Code" to "BR",
            "X-App-Country-Lang" to "pt-BR",
            "X-App-Sim-Country" to "br",
            "X-App-Sim-Operator" to "VIVO",
            "X-App-Sim-Name" to "VIVO",
            "X-App-Network-Country" to "br",
            "X-App-Version-Name" to appVersion,
            "X-App-Version-Code" to appVersionCode,
            "X-App-CurrentDate" to System.currentTimeMillis(),
            "X-App-Ads-Engine" to "v2",
            "X-App-Vpn-Enable" to false,
            "X-App-Is-Emulator" to false,
            "X-App-Valid-Access" to true,
            "X-App-Version-Release" to android.os.Build.VERSION.RELEASE,
            "X-App-Model" to android.os.Build.MODEL,
            "X-App-Manufacturer" to android.os.Build.MANUFACTURER,
            "X-App-Sdk-Int" to android.os.Build.VERSION.SDK_INT,
            "X-App-Native-Cast" to "true",
            "X-App-Update" to "v11",
            "X-App-Ads" to "false",
        )
        val json = payload.toJson()
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(appKey.toByteArray(Charsets.UTF_8), "AES"))
        val encrypted = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    private fun apiHeaders(): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "User-Agent" to ua,
        "X-App-Type" to "smartgo",
        "X-App-Variant" to "store",
        "X-App-Version" to appVersion,
        "X-App-Data" to buildAppData(),
    )

    private fun streamHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Accept" to "*/*",
        "Referer" to referer,
    )

    // -------------------------------------------------------------------------
    // API helpers
    // -------------------------------------------------------------------------

    private suspend fun apiGet(path: String): String {
        return app.get(
            apiBase + path.removePrefix("/"),
            headers = apiHeaders(),
        ).text
    }

    private suspend fun apiPostForm(path: String, body: String): String {
        return app.post(
            apiBase + path.removePrefix("/"),
            headers = apiHeaders() + mapOf(
                "Content-Type" to "application/x-www-form-urlencoded"
            ),
            data = body.split("&").associate {
                val (k, v) = it.split("=", limit = 2)
                k to v
            },
        ).text
    }

    // -------------------------------------------------------------------------
    // Models (mínimos)
    // -------------------------------------------------------------------------

    data class Pagination(
        @JsonProperty("page") val page: Int? = null,
        @JsonProperty("pages") val pages: Int? = null,
    )

    data class TypeItem(
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("name") val name: String? = null,
    )

    data class PostsResponse(
        @JsonProperty("content") val content: List<PostItem>? = null,
        @JsonProperty("pagination") val pagination: Pagination? = null,
    )

    data class PostItem(
        @JsonProperty("id") val id: Long? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("tmdb_id") val tmdbId: String? = null,
        @JsonProperty("year") val year: Int? = null,
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("backdrop") val backdrop: String? = null,
        @JsonProperty("type") val type: TypeItem? = null,
    )

    data class HomeResponse(
        @JsonProperty("sections") val sections: List<HomeSection>? = null,
    )

    data class HomeSection(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("items") val items: List<PostItem>? = null,
    )

    data class PostDetailResponse(
        @JsonProperty("content") val content: PostDetail? = null
    )

    data class GenreItem(
        @JsonProperty("id") val id: Long? = null,
        @JsonProperty("name") val name: String? = null,
    )

    data class PostDetail(
        @JsonProperty("id") val id: Long? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("backdrop") val backdrop: String? = null,
        @JsonProperty("year") val year: Int? = null,
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("genres") val genres: List<GenreItem>? = null,
        @JsonProperty("seasons") val seasons: List<SeasonItem>? = null,
    )

    data class SeasonItem(
        @JsonProperty("id") val id: Long? = null,
        @JsonProperty("number") val number: Int? = null,
        @JsonProperty("name") val name: String? = null,
    )

    data class EpisodesResponse(
        @JsonProperty("content") val content: List<EpisodeItem>? = null,
        @JsonProperty("pagination") val pagination: Pagination? = null,
    )

    data class EpisodeItem(
        @JsonProperty("id") val id: Long? = null,
        @JsonProperty("episode_number") val episodeNumber: Int? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("backdrop") val backdrop: String? = null,
        @JsonProperty("overview") val overview: String? = null,
    )

    data class PlayerResponse(
        @JsonProperty("success") val success: Boolean? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("subtitle") val subtitle: String? = null,
        @JsonProperty("content") val content: List<PlayerSource>? = null,
    )

    data class PlayerSource(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("is_enc") val isEnc: Boolean? = null,
        @JsonProperty("is_proxy") val isProxy: Boolean? = null,
        @JsonProperty("cache_key") val cacheKey: String? = null,
    )

    data class PlaylistResponse(
        @JsonProperty("results") val results: List<PlaylistItem>? = null,
        @JsonProperty("perPage") val perPage: Int? = null,
        @JsonProperty("cursor") val cursor: String? = null,
    )

    data class PlaylistItem(
        @JsonProperty("href") val href: String? = null,
        @JsonProperty("score") val score: Int? = null,
    )

    /** Payload passado de load → loadLinks via data string */
    data class LinkData(
        val epId: Long, // id do episódio, ou id do filme quando isMovie = true
        val title: String?,
        val subtitle: String?,
        val isMovie: Boolean = false,
    )

    // -------------------------------------------------------------------------
    // MainAPI
    // -------------------------------------------------------------------------

    /** Idioma do post: DUB = dublado, LEG = legendado, DUAL = os dois. */
    private fun isDub(lang: String?) = lang == "DUB" || lang == "DUAL"

    /** Legendado também é o padrão quando o idioma vem vazio ou desconhecido. */
    private fun isSub(lang: String?) = lang == "LEG" || lang == "DUAL" || !isDub(lang)

    /** Converte um item da API em resultado de busca/catálogo (url = .../post/{tipo}/{id}). */
    private fun PostItem.toSearchResponse(): SearchResponse? {
        val postId = id ?: return null
        val title = name ?: return null
        val slug = type?.slug ?: "animes"
        val postPoster = poster
        val postYear = year
        val postLang = this.lang
        val url = "$mainUrl/post/$slug/$postId"
        // AnimeSearchResponse é o único card com selo DUB/LEG; o TvType mantém a categoria
        val tvType = when (slug) {
            "filmes" -> TvType.Movie
            "animes" -> TvType.Anime
            "doramas" -> TvType.AsianDrama
            else -> TvType.TvSeries
        }
        return newAnimeSearchResponse(title, url, tvType) {
            this.posterUrl = postPoster
            this.year = postYear
            if (!postLang.isNullOrBlank()) {
                // DUAL entra nos dois selos
                addDubStatus(dubExist = isDub(postLang), subExist = isSub(postLang))
            }
        }
    }

    /** Seção da home do app (título igual ao da lista), na ordem que o app mostra. */
    private suspend fun getHomeItems(title: String): List<SearchResponse> {
        val now = System.currentTimeMillis()
        val cached = homeCache
        val home = if (cached != null && now - homeCacheAt < HOME_CACHE_MS) cached else {
            val fresh = parseJson<HomeResponse>(apiGet("home"))
            homeCache = fresh
            homeCacheAt = now
            fresh
        }
        return home?.sections.orEmpty()
            .firstOrNull { it.title.equals(title, ignoreCase = true) }
            ?.items.orEmpty()
            .mapNotNull { it.toSearchResponse() }
    }

    /** Seção "TOP 10 DE HOJE" do endpoint home: uma página só, sem paginação. */
    private suspend fun getTop10(request: MainPageRequest): HomePageResponse {
        return newHomePageResponse(request.name, getHomeItems(TOP10_TITLE), false)
    }

    /** Lista mista (ex.: Séries = séries + doramas), como a seção correspondente do app. */
    private suspend fun getMixedItems(request: MainPageRequest, page: Int): Pair<List<SearchResponse>, Boolean> {
        val slugs = request.data.removePrefix(MIX_PREFIX).split(",").filter { it.isNotBlank() }
        val responses = slugs.map { slug ->
            parseJson<PostsResponse>(apiGet("posts?type=$slug&query=&sort=date&order=desc&page=$page"))
        }
        val lists = responses.map { res -> res?.content.orEmpty().mapNotNull { it.toSearchResponse() } }
        // Intercala os tipos, sem repetir o mesmo título
        val items = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        for (i in 0 until (lists.maxOfOrNull { it.size } ?: 0)) {
            for (list in lists) {
                val item = list.getOrNull(i) ?: continue
                if (seen.add(item.url)) items.add(item)
            }
        }
        val hasNext = responses.any { (it?.pagination?.page ?: page) < (it?.pagination?.pages ?: page) }
        return items to hasNext
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == TOP10_DATA) return getTop10(request)
        val (items, hasNext) = if (request.data.startsWith(MIX_PREFIX)) {
            getMixedItems(request, page)
        } else {
            val sep = if (request.data.contains("?")) "&" else "?"
            val text = apiGet("${request.data}${sep}page=$page")
            val res = parseJson<PostsResponse>(text)
            val current = res?.pagination?.page ?: page
            val total = res?.pagination?.pages ?: page
            res?.content.orEmpty().mapNotNull { it.toSearchResponse() } to (current < total)
        }
        if (page > 1) return newHomePageResponse(request.name, items, hasNext)
        // Página 1: a seção da home do app na ordem exata + o resto da página 1 da API, sem repetir
        val merged = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        for (item in getHomeItems(request.name) + items) if (seen.add(item.url)) merged.add(item)
        return newHomePageResponse(request.name, merged, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val text = apiGet("posts?type=&query=${URLEncoder.encode(query, "UTF-8")}&page=1")
        val res = parseJson<PostsResponse>(text) ?: return emptyList()
        return res.content.orEmpty().mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse? {
        // url = https://smartgooficial.dev/post/{tipo}/{id}
        val parts = url.substringAfter("/post/").split("/")
        val type = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return null
        val postId = parts.getOrNull(1)?.toLongOrNull() ?: return null

        val detailText = apiGet("post/$type/$postId")
        val detail = parseJson<PostDetailResponse>(detailText)?.content ?: return null
        val title = detail.name ?: "SmartGo"
        val genreTags = detail.genres.orEmpty()
            .mapNotNull { it.name?.trim() }
            .filter { it.isNotEmpty() && it.lowercase() !in HIDDEN_GENRES }

        if (type == "filmes") {
            return newMovieLoadResponse(
                title,
                url,
                TvType.Movie,
                LinkData(epId = postId, title = title, subtitle = null, isMovie = true).toJson()
            ) {
                this.posterUrl = detail.poster
                this.backgroundPosterUrl = detail.backdrop
                this.plot = detail.description
                this.year = detail.year
                this.tags = genreTags
            }
        }

        val episodes = mutableListOf<Episode>()
        for (season in detail.seasons.orEmpty()) {
            val sid = season.id ?: continue
            val sNum = season.number ?: 1

            // Cada página traz 20 episódios; busca todas (limite de segurança: 50)
            var page = 1
            var pages = 1
            do {
                val epsText = apiGet("season/$sid/episodes?page=$page")
                val res = parseJson<EpisodesResponse>(epsText)
                for (ep in res?.content.orEmpty()) {
                    val epId = ep.id ?: continue
                    episodes.add(
                        newEpisode(
                            // data para loadLinks: JSON serializado
                            LinkData(
                                epId = epId,
                                title = title,
                                subtitle = ep.name ?: "S${sNum}E${ep.episodeNumber ?: "?"}",
                            ).toJson()
                        ) {
                            this.name = ep.name ?: "Episódio ${ep.episodeNumber}"
                            this.season = sNum
                            this.episode = ep.episodeNumber
                            this.posterUrl = ep.backdrop
                            this.description = ep.overview
                        }
                    )
                }
                pages = res?.pagination?.pages ?: 1
                page++
            } while (page <= pages && page <= 50)
        }

        // AnimeLoadResponse é o único com selo DUB/LEG; vale para todos os tipos com episódios
        val tvType = when (type) {
            "animes" -> TvType.Anime
            "doramas" -> TvType.AsianDrama
            else -> TvType.TvSeries
        }
        return newAnimeLoadResponse(
            name = title,
            url = url,
            type = tvType,
        ) {
            this.posterUrl = detail.poster
            this.backgroundPosterUrl = detail.backdrop
            this.plot = detail.description
            this.year = detail.year
            this.tags = genreTags
            // Os episódios trazem as fontes de cada idioma; o status só organiza a lista
            if (isDub(detail.lang)) addEpisodes(DubStatus.Dubbed, episodes)
            if (isSub(detail.lang)) addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val linkData = try {
            parseJson<LinkData>(data)
        } catch (_: Exception) {
            // fallback: data = ep_id puro
            LinkData(epId = data.toLongOrNull() ?: return false, title = null, subtitle = null)
        } ?: return false

        val playerText = if (linkData.isMovie) {
            apiPostForm("player/movie", "movie_id=${linkData.epId}&action_type=PLAY")
        } else {
            apiPostForm("player/episode", "ep_id=${linkData.epId}&action_type=PLAY")
        }
        val player = parseJson<PlayerResponse>(playerText) ?: return false
        if (player.success != true) return false

        // Servidores repetidos (mesma URL) aparecem com tipos diferentes; fica só o primeiro
        val sources = player.content.orEmpty().distinctBy { it.url }
        if (sources.isEmpty()) return false

        var found = false
        for (src in sources) {
            val playUrl = src.url ?: continue

            // A playlist JSON é o “manifest” real.
            // O SrTplDecryptInterceptor converte o JSON em m3u8 e descriptografa os segmentos.

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "${src.name ?: name} (${src.lang ?: "?"})",
                    url = playUrl,
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                    this.headers = streamHeaders()
                    // O player devolve M3U8 (criptografado em sr-tpl) e MP4 direto
                    this.type = if (src.type.equals("M3U8", ignoreCase = true) ||
                        playUrl.contains(".m3u8", ignoreCase = true)
                    ) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                }
            )
            found = true
        }
        return found
    }

    /**
     * Interceptor que descriptografa segmentos sr-tpl on-the-fly.
     * Essencial para o ExoPlayer receber MPEG-TS limpo.
     */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        return SrTplDecryptInterceptor()
    }
}
