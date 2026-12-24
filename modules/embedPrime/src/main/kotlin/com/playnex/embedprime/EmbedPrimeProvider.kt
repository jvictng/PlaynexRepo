package com.playnex.embedprime

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities

/**
 * Provider EmbedTVPrime (embedprime.lat) para CloudStream: canais de TV ao vivo e jogos.
 *
 * API pública do próprio site:
 *  - /api/canais: lista de canais ({id, nome, categoria, logo})
 *  - /api/jogos: jogos ({id, time1, time2, campeonato, horario, capa1})
 *  - /api/player/canais/<id> e /api/player/jogos/<id>: {nome, tipo, stream} (m3u8)
 *
 * Os jogos só liberam o player 30 minutos antes do início.
 */
private const val CATEGORY_PREFIX = "cat:"
private const val CHANNEL_CACHE_MS = 60_000L

class EmbedPrimeProvider : MainAPI() {
    override var mainUrl = "https://embedprime.lat"
    override var name = "EmbedPrime"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Live)

    // Uma fileira por categoria do site (sem o prefixo "Canais | ") + jogos.
    // Cards horizontais: os logos de canal ficam melhores em paisagem.
    override val mainPage = mainPageOf(
        mainPage("jogos", "Jogos", horizontalImages = true),
        mainPage("cat:Filmes e Series", "Filmes e Series", horizontalImages = true),
        mainPage("cat:Kids", "Kids", horizontalImages = true),
        mainPage("cat:Abertos", "Abertos", horizontalImages = true),
        mainPage("cat:Variados", "Variados", horizontalImages = true),
        mainPage("cat:Noticias", "Noticias", horizontalImages = true),
        mainPage("cat:Esportes", "Esportes", horizontalImages = true),
        mainPage("cat:Discovery", "Discovery", horizontalImages = true),
        mainPage("cat:Globo", "Globo", horizontalImages = true),
        mainPage("cat:24 Horas", "24 Horas", horizontalImages = true),
        mainPage("cat:SBT", "SBT", horizontalImages = true),
        mainPage("cat:Adultos", "Adultos", horizontalImages = true),
    )

    private var channelsCache: List<Channel>? = null
    private var channelsCacheAt = 0L

    /** Canais com cache curto: todas as fileiras de categoria leem a mesma lista. */
    private suspend fun channels(): List<Channel> {
        val now = System.currentTimeMillis()
        val cached = channelsCache
        if (cached != null && now - channelsCacheAt < CHANNEL_CACHE_MS) return cached
        val fresh = parseJson<List<Channel>>(getJson("/api/canais")).orEmpty()
        channelsCache = fresh
        channelsCacheAt = now
        return fresh
    }

    private suspend fun getJson(path: String): String =
        app.get("$mainUrl$path", headers = mapOf("Accept" to "application/json")).text

    /** Jogos da API: a capa (capa1) aparece nos cards e no load(). */
    private suspend fun matches(): List<Match> =
        parseJson<List<Match>>(getJson("/api/jogos")).orEmpty()

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request.name, emptyList(), false)
        val items = when {
            request.data == "jogos" -> matches().mapNotNull { it.toSearchResponse() }
            request.data.startsWith(CATEGORY_PREFIX) -> {
                val categoria = "Canais | " + request.data.removePrefix(CATEGORY_PREFIX)
                channels().filter { it.categoria == categoria }.mapNotNull { it.toSearchResponse() }
            }
            else -> emptyList()
        }
        return newHomePageResponse(request, items, false)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        // Não há endpoint de busca: filtra os canais pelo nome
        return channels()
            .filter { it.nome?.contains(query, ignoreCase = true) == true }
            .mapNotNull { it.toSearchResponse() }
    }

    private fun Channel.toSearchResponse(): SearchResponse? {
        val channelId = id ?: return null
        val channelName = nome ?: return null
        return newLiveSearchResponse(channelName, "$mainUrl/api/player/canais/$channelId", TvType.Live) {
            this.posterUrl = logo
        }
    }

    private fun Match.toSearchResponse(): SearchResponse? {
        val matchId = id ?: return null
        val title = listOfNotNull(time1, time2).joinToString(" x ").takeIf { it.isNotBlank() }
            ?: return null
        return newLiveSearchResponse(title, "$mainUrl/api/player/jogos/$matchId", TvType.Live) {
            this.posterUrl = capa1
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val info = parseJson<StreamInfo>(
            app.get(url, headers = mapOf("Accept" to "application/json", "Referer" to "$mainUrl/")).text
        ) ?: return null
        val stream = info.stream?.takeIf { it.isNotBlank() } ?: return null
        // dataUrl = o próprio stream, então o loadLinks não precisa buscar de novo
        val response = newLiveStreamLoadResponse(info.nome ?: name, url, stream)
        // A API do player não traz logo/capa: casa pelo id (último segmento da url)
        val id = url.trimEnd('/').substringAfterLast('/')
        when {
            // Só canal tem EPG
            url.contains("/api/player/canais/") -> {
                response.posterUrl = runCatching {
                    channels().firstOrNull { it.id == id }?.logo
                }.getOrNull()
                response.plot = epgPlot(id)
            }
            url.contains("/api/player/jogos/") -> {
                response.posterUrl = runCatching {
                    matches().firstOrNull { it.id == id }?.capa1
                }.getOrNull()
            }
        }
        return response
    }

    /** EPG do canal (pode dar 502 ou demorar): qualquer falha só deixa o plot vazio. */
    private suspend fun epgPlot(channelId: String): String? {
        val epg = runCatching {
            parseJson<EpgResponse>(
                app.get(
                    "$mainUrl/api/epg?canal=$channelId",
                    headers = mapOf("Accept" to "application/json", "Referer" to "$mainUrl/"),
                    timeout = 8,
                ).text
            )
        }.getOrNull() ?: return null
        val now = epg.agora?.titulo?.takeIf { it.isNotBlank() }
            ?: epg.agora?.descricao?.takeIf { it.isNotBlank() }
        val next = epg.proximo?.titulo?.takeIf { it.isNotBlank() }
        return listOfNotNull(
            now?.let { "Agora: $it" },
            next?.let { "A seguir: $it" },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        callback.invoke(
            newExtractorLink(name, name, data) {
                this.referer = "$mainUrl/"
                this.quality = Qualities.Unknown.value
                this.type = if (data.contains(".m3u8", ignoreCase = true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }
            }
        )
        return true
    }

    // --- modelos ---

    data class Channel(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("nome") val nome: String? = null,
        @JsonProperty("categoria") val categoria: String? = null,
        @JsonProperty("logo") val logo: String? = null,
    )

    data class Match(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("titulo") val titulo: String? = null,
        @JsonProperty("time1") val time1: String? = null,
        @JsonProperty("time2") val time2: String? = null,
        @JsonProperty("campeonato") val campeonato: String? = null,
        @JsonProperty("horario") val horario: String? = null,
        @JsonProperty("capa1") val capa1: String? = null,
    )

    data class StreamInfo(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("nome") val nome: String? = null,
        @JsonProperty("tipo") val tipo: String? = null,
        @JsonProperty("stream") val stream: String? = null,
    )

    data class EpgResponse(
        @JsonProperty("agora") val agora: EpgProgram? = null,
        @JsonProperty("proximo") val proximo: EpgProgram? = null,
    )

    data class EpgProgram(
        @JsonProperty("titulo") val titulo: String? = null,
        @JsonProperty("descricao") val descricao: String? = null,
    )
}
