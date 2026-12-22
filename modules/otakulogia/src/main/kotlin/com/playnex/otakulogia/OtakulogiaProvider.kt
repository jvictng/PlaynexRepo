package com.playnex.otakulogia

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Provider Otakulogia para CloudStream.
 *
 * O site (otakulogia.com) é uma SPA e a API é GraphQL em api.otakulogia.com/graphql:
 *  - home: homeHighlights / latestReleases
 *  - busca: searchAnimes(input: {query})
 *  - detalhe: animeBySlug(slug) -> upstreamCid; animeCatalogDetail(upstreamCid) -> temporadas e episódios
 *  - player: SingleVideo(input: {videoId: <upstreamId>}) -> ARRAY com video_url
 */
class OtakulogiaProvider : MainAPI() {
    override var mainUrl = "https://otakulogia.com"
    override var name = "Otakulogia"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.TvSeries, TvType.Movie)

    private val apiUrl = "https://api.otakulogia.com/graphql"
    private val mapper = ObjectMapper()
    private val animeFields = "name slug year posterUrl audioMix"
    private val episodeTitle = Regex("T\\s*(\\d+)\\s*EP\\.?\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val episodeNumberTitle = Regex("Epis[oó]dio\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val seasonNumberName = Regex("Temporada\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val seasonNumberPrefix = Regex("^\\s*T\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val seasonSpecial = Regex("\\b(especial|specials?|ova|oad)\\b", RegexOption.IGNORE_CASE)
    private val episodeOrder = compareBy<Episode>({ it.season ?: 0 }, { it.episode ?: 0 })

    override val mainPage = mainPageOf(
        "latest" to "Últimos lançamentos",
        "cat:ANIME" to "Animes",
        "cat:FILME" to "Filmes",
        "cat:DONG" to "Donghuas",
        "cat:DESEN" to "Desenhos",
    )

    /** POST GraphQL na API e devolve o JSON da resposta (o campo `data`). */
    private suspend fun gql(query: String, variables: Map<String, Any?> = emptyMap()): JsonNode {
        val body = mapper.writeValueAsString(mapOf("query" to query, "variables" to variables))
        val res = app.post(
            apiUrl,
            headers = mapOf(
                "Content-Type" to "application/json",
                "Origin" to mainUrl,
                "User-Agent" to USER_AGENT,
            ),
            requestBody = body.toRequestBody("application/json".toMediaType()),
        )
        return mapper.readTree(res.text).path("data")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        val items: List<SearchResponse>
        var hasNext = false
        when {
            data == "latest" -> {
                if (page > 1) return newHomePageResponse(request.name, emptyList(), false)
                items = gql("{ latestReleases { items { $animeFields } } }").path("latestReleases").path("items")
                    .mapNotNull { it.toSearchResponse() }
            }
            data.startsWith(CATEGORY_PREFIX) -> {
                val (kind, catName) = categoryOf(data.removePrefix(CATEGORY_PREFIX))
                val categoryId = gql(
                    "query K(\$input: CategoryByKindNameInput!) { categoryByKindName(input: \$input) { id } }",
                    mapOf("input" to mapOf("kind" to kind, "name" to catName)),
                ).path("categoryByKindName").path("id").asText(null)
                    ?: return newHomePageResponse(request.name, emptyList(), false)
                val offset = (page - 1) * PAGE_SIZE
                val res = gql(
                    "query X(\$input: AnimesByCategoryInput!) { animesByCategory(input: \$input) { total items { $animeFields } } }",
                    mapOf("input" to mapOf("categoryId" to categoryId, "limit" to PAGE_SIZE, "offset" to offset)),
                ).path("animesByCategory")
                items = res.path("items").mapNotNull { it.toSearchResponse() }
                hasNext = offset + items.size < res.path("total").asInt(0)
            }
            else -> return newHomePageResponse(request.name, emptyList(), false)
        }
        return newHomePageResponse(request.name, items, hasNext)
    }

    /** Seções da navegação do site: tipo de conteúdo ou áudio. */
    private fun categoryOf(navKey: String): Pair<String, String> = when (navKey) {
        "DONG" -> "CONTENT_TYPE" to "dong"
        "DESEN" -> "CONTENT_TYPE" to "desen"
        "FILME" -> "CONTENT_TYPE" to "filme"
        else -> "CONTENT_TYPE" to "anime"
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val items = gql(
            "query S(\$input: SearchAnimesInput) { searchAnimes(input: \$input) { items { $animeFields } } }",
            mapOf("input" to mapOf("query" to query)),
        ).path("searchAnimes").path("items")
        return items.mapNotNull { it.toSearchResponse() }
    }

    private fun JsonNode.toSearchResponse(): SearchResponse? {
        val title = text("name") ?: return null
        val slug = text("slug") ?: return null
        val audio = text("audioMix").orEmpty()
        return newAnimeSearchResponse(title, "$mainUrl/anime/$slug", TvType.Anime) {
            this.posterUrl = text("posterUrl")
            if (path("year").isNumber) this.year = path("year").asInt()
            // DUAL entra nos dois selos
            addDubStatus(
                dubExist = audio.contains("DUB", ignoreCase = true),
                subExist = audio.contains("LEG", ignoreCase = true) ||
                    !audio.contains("DUB", ignoreCase = true),
            )
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val slug = url.substringAfterLast('/')
        val anime = gql(
            "query A(\$slug: String!) { animeBySlug(slug: \$slug) { name slug synopsis posterUrl upstreamCid } }",
            mapOf("slug" to slug),
        ).path("animeBySlug")
        val cid = anime.path("upstreamCid").asInt(0)
        if (cid <= 0) return null
        val title = anime.text("name") ?: slug

        val detail = gql(
            "query C(\$cid: Int!) { animeCatalogDetail(upstreamCid: \$cid) { seasons { upstreamTid name audioType } episodes { upstreamId upstreamTempId title episodeNumber thumbnailLarge audioType } } }",
            mapOf("cid" to cid),
        ).path("animeCatalogDetail")

        // Temporada pelo NOME da temporada (nunca pela posição da lista do catálogo)
        val seasonNumber = HashMap<Int, Int?>()
        val seasonAudio = HashMap<Int, String>()
        var maxSeason = 0
        for (season in detail.path("seasons")) {
            val tid = season.path("upstreamTid").asInt(0)
            if (tid <= 0) continue
            val seasonName = season.text("name").orEmpty()
            // Especiais/OVAs vão para a temporada 0
            val number = if (seasonSpecial.find(seasonName) != null) 0 else {
                seasonNumberName.find(seasonName)?.groupValues?.get(1)?.toIntOrNull()
                    ?: seasonNumberPrefix.find(seasonName)?.groupValues?.get(1)?.toIntOrNull()
            }
            seasonNumber[tid] = number
            seasonAudio[tid] = season.text("audioType").orEmpty()
            if (number != null && number > maxSeason) maxSeason = number
        }
        // Temporadas sem número (filmes/especiais) vão para um balde único no fim
        val specialSeason = maxSeason + 1

        val rawEpisodes = detail.path("episodes").toList()
        val episodes = rawEpisodes.filter { it.path("upstreamId").asInt(0) > 0 }

        // Catálogo com exatamente 1 episódio cujo título começa com "Filme" -> filme
        val only = rawEpisodes.singleOrNull()
        if (only != null && only.path("upstreamId").asInt(0) > 0 &&
            only.text("title").orEmpty().trimStart().startsWith("Filme", ignoreCase = true)
        ) {
            val videoId = only.path("upstreamId").asInt(0)
            return newMovieLoadResponse(title, url, TvType.Movie, "$mainUrl/watch/$videoId") {
                this.posterUrl = anime.text("posterUrl")
                this.plot = anime.text("synopsis")
            }
        }

        val dubEpisodes = ArrayList<Episode>()
        val subEpisodes = ArrayList<Episode>()
        // Garante um par (temporada, episódio) único por áudio
        val usedKeys = HashSet<String>()
        for (ep in episodes) {
            val videoId = ep.path("upstreamId").asInt(0)
            val titleText = ep.text("title").orEmpty()
            val tid = ep.path("upstreamTempId").asInt(0)
            val season = seasonNumber[tid] ?: specialSeason

            val parsed = episodeTitle.find(titleText)
            var number = parsed?.groupValues?.get(2)?.toIntOrNull()
                ?: episodeNumberTitle.find(titleText)?.groupValues?.get(1)?.toIntOrNull()
                ?: 1

            // Áudio do episódio; se vazio, o da temporada
            val audio = ep.text("audioType").orEmpty().ifBlank { seasonAudio[tid].orEmpty() }
            val isDub = audio.contains("DUB", ignoreCase = true)
            val audioKey = if (isDub) "d" else "s"
            while (!usedKeys.add("$audioKey-$season-$number")) number++

            val episode = newEpisode("$mainUrl/watch/$videoId") {
                this.name = titleText
                this.season = season
                this.episode = number
                this.posterUrl = ep.text("thumbnailLarge")
            }
            if (isDub) dubEpisodes.add(episode) else subEpisodes.add(episode)
        }
        if (dubEpisodes.isEmpty() && subEpisodes.isEmpty()) return null

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = anime.text("posterUrl")
            this.plot = anime.text("synopsis")
            // Os episódios trazem o áudio de cada um; o status só organiza a lista
            if (dubEpisodes.isNotEmpty()) addEpisodes(DubStatus.Dubbed, dubEpisodes.sortedWith(episodeOrder))
            if (subEpisodes.isNotEmpty()) addEpisodes(DubStatus.Subbed, subEpisodes.sortedWith(episodeOrder))
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val videoId = data.substringAfterLast('/').toIntOrNull() ?: return false
        val videos = gql(
            "query SV(\$input: SingleVideoInput!) { SingleVideo(input: \$input) }",
            mapOf("input" to mapOf("videoId" to videoId.toString())),
        ).path("SingleVideo").path("ARRAY")

        var found = false
        for (video in videos) {
            val videoUrl = video.text("video_url") ?: continue
            val audio = video.text("audio_type") ?: "Auto"
            callback.invoke(
                newExtractorLink(name, "$name - $audio", videoUrl) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf(
                        "Referer" to "$mainUrl/",
                        "User-Agent" to USER_AGENT,
                    )
                    // O CDN entrega MP4 direto (e HLS quando existir)
                    this.type = if (videoUrl.contains(".m3u8", ignoreCase = true)) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    }
                }
            )
            found = true
        }
        return found
    }

    private fun JsonNode?.text(field: String): String? {
        val node = this?.path(field) ?: return null
        return if (node.isTextual && node.asText().isNotBlank()) node.asText() else null
    }
}

private const val CATEGORY_PREFIX = "cat:"
private const val PAGE_SIZE = 20
private const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
