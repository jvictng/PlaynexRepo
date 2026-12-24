package com.playnex.brflixtv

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

private const val CATEGORY_PREFIX = "cat:"
private const val BROWSER_UA =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
private const val CHANNEL_CACHE_MS = 60_000L

private val PLAY_URL = Regex("https://v1\\.rdembed\\.online/__play/[^\"'<\\s]+")
private val IFRAME_SRC = Regex("<iframe[^>]+src=\"([^\"]+)\"")
private val LABEL = Regex("\"label\":\"([^\"]*)\"")
private val REF = Regex("\"ref\":\"([^\"]+)\"")
private val NON_EMPTY_SRC = Regex("\"src\":\"([^\"]+)\"")

/**
 * Provider BRFlix TV para CloudStream: canais ao vivo e eventos de esporte.
 *
 * API pública do site (brflix.online):
 *  - /api/live/channels: canais ({id, name, logo_url, embed_url, category, EPG})
 *  - /api/live/eventos: eventos ({time1, time2, poster, play_event_direct_url})
 *
 * Cada canal/evento abre num embed que gera uma URL `__play` assinada (de uso único),
 * que aponta para um player iframe; esse player entrega uma referência que, via POST JSON,
 * devolve o manifesto HLS final.
 */
class BrFlixTVProvider : MainAPI() {
    override var mainUrl = "https://brflix.online"
    override var name = "BRFlixTV"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Live)

    // Cards horizontais: as capas dos canais ficam melhores em paisagem
    override val mainPage = mainPageOf(
        mainPage("cat:Variedades", "Variedades", horizontalImages = true),
        mainPage("cat:Séries", "Séries", horizontalImages = true),
        mainPage("cat:Realitys", "Realitys", horizontalImages = true),
        mainPage("cat:Canais Abertos", "Canais Abertos", horizontalImages = true),
        mainPage("cat:Esportes", "Esportes", horizontalImages = true),
        mainPage("cat:Notícias", "Notícias", horizontalImages = true),
        mainPage("cat:Infantil", "Infantil", horizontalImages = true),
        mainPage("cat:Filmes", "Filmes", horizontalImages = true),
        mainPage("cat:Documentários", "Documentários", horizontalImages = true),
        mainPage("cat:Adulto", "Adulto", horizontalImages = true),
        mainPage("cat:Desenhos", "Desenhos", horizontalImages = true),
        mainPage("cat:MiamiTV", "MiamiTV", horizontalImages = true),
        mainPage("cat:Geral", "Geral", horizontalImages = true),
        mainPage("cat:Inglês", "Inglês", horizontalImages = true),
        mainPage("cat:24 Horas", "24 Horas", horizontalImages = true),
        mainPage("eventos", "Eventos", horizontalImages = true),
    )

    private var channelsCache: List<Channel>? = null
    private var channelsCacheAt = 0L

    private suspend fun channels(): List<Channel> {
        val now = System.currentTimeMillis()
        val cached = channelsCache
        if (cached != null && now - channelsCacheAt < CHANNEL_CACHE_MS) return cached
        val fresh = parseJson<ChannelsResponse>(
            app.get("$mainUrl/api/live/channels", headers = mapOf("Accept" to "application/json")).text
        )?.data.orEmpty()
        channelsCache = fresh
        channelsCacheAt = now
        return fresh
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request, emptyList(), false)
        val items = when {
            request.data == "eventos" -> events()
            request.data.startsWith(CATEGORY_PREFIX) -> {
                val categoria = request.data.removePrefix(CATEGORY_PREFIX)
                channels().filter { it.category == categoria }.mapNotNull { it.toSearchResponse() }
            }
            else -> emptyList()
        }
        return newHomePageResponse(request, items, false)
    }

    override suspend fun search(query: String): List<SearchResponse>? =
        channels().filter { it.name?.contains(query, ignoreCase = true) == true }
            .mapNotNull { it.toSearchResponse() }

    private fun Channel.toSearchResponse(): SearchResponse? {
        val channelName = name ?: return null
        val embed = embedUrl ?: return null
        return newLiveSearchResponse(channelName, embed, TvType.Live) {
            this.posterUrl = logoUrl
        }
    }

    private suspend fun events(): List<SearchResponse> {
        val list = parseJson<EventsResponse>(
            app.get("$mainUrl/api/live/eventos", headers = mapOf("Accept" to "application/json")).text
        )?.data.orEmpty()
        return list.mapNotNull { event ->
            val embed = event.playEventDirectUrl ?: return@mapNotNull null
            val title = listOfNotNull(event.time1, event.time2).joinToString(" x ")
                .takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newLiveSearchResponse(title, embed, TvType.Live) {
                this.posterUrl = event.poster
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val (label, stream) = resolve(url) ?: return null
        val response = newLiveStreamLoadResponse(label.ifBlank { name }, url, stream)
        // EPG já vem no JSON de canais: casa o canal pelo embed_url (é a url do card)
        val channel = runCatching { channels().firstOrNull { it.embedUrl == url } }.getOrNull()
        // O hero usa o poster do load(): o logo do canal também vem do JSON de canais
        response.posterUrl = channel?.logoUrl
        val now = channel?.nowPlayingTitle?.takeIf { it.isNotBlank() }
        if (channel != null && channel.nowPlayingHasGuide == true && now != null) {
            val next = channel.nowPlayingNextProgrammes?.firstOrNull()?.let { item ->
                when (item) {
                    is String -> item
                    is Map<*, *> -> (item["title"] ?: item["name"]) as? String
                    else -> null
                }
            }?.takeIf { it.isNotBlank() }
            response.plot = "Agora: $now" + (next?.let { " · A seguir: $it" } ?: "")
        }
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        callback.invoke(
            newExtractorLink(name, name, data) {
                this.quality = Qualities.Unknown.value
                // O CDN recusa o User-Agent do okhttp e o Referer do brflix.online (403);
                // sem Referer e com UA de navegador responde 200.
                this.headers = mapOf("User-Agent" to BROWSER_UA)
                // É HLS (o manifesto pode vir como __index.txt, sem .m3u8 na URL)
                this.type = ExtractorLinkType.M3U8
            }
        )
        return true
    }

    /** Segue a cadeia embed -> __play -> iframe -> referência e devolve (rótulo, manifesto HLS). */
    private suspend fun resolve(embedUrl: String): Pair<String, String>? {
        val embed = app.get(embedUrl, headers = mapOf("Referer" to "$mainUrl/")).text
        val playUrl = PLAY_URL.find(embed.replace("&amp;", "&"))?.value ?: return null

        val playPage = app.get(playUrl, headers = mapOf("Referer" to embedUrl)).text
        val iframeUrl = IFRAME_SRC.find(playPage)?.groupValues?.get(1) ?: return null

        val playerPage = app.get(iframeUrl, headers = mapOf("Referer" to "https://v1.rdembed.online/")).text
        val label = LABEL.find(playerPage)?.groupValues?.get(1)
            ?.replace("\\u0026", "&").orEmpty()

        val ref = REF.find(playerPage)?.groupValues?.get(1)?.replace("\\/", "/")
        if (ref == null) {
            val src = NON_EMPTY_SRC.find(playerPage)?.groupValues?.get(1)?.replace("\\/", "/")
                ?: return null
            return label to src
        }

        // O player vive no mesmo host do iframe (ex.: https://penterosa.lat/?token)
        val base = iframeUrl.substringBefore("?").trimEnd('/')
        val json = app.post(
            "$base$ref",
            headers = mapOf("Accept" to "application/json", "Referer" to "$base/"),
        ).text
        val src = parseJson<SourceResponse>(json)?.src ?: return null
        return label to src
    }

    // --- modelos ---

    data class ChannelsResponse(
        @JsonProperty("success") val success: Boolean? = null,
        @JsonProperty("data") val data: List<Channel>? = null,
    )

    data class Channel(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("logo_url") val logoUrl: String? = null,
        @JsonProperty("embed_url") val embedUrl: String? = null,
        @JsonProperty("category") val category: String? = null,
        @JsonProperty("now_playing_title") val nowPlayingTitle: String? = null,
        @JsonProperty("now_playing_has_guide") val nowPlayingHasGuide: Boolean? = null,
        @JsonProperty("now_playing_next_programmes") val nowPlayingNextProgrammes: List<Any?>? = null,
    )

    data class EventsResponse(
        @JsonProperty("data") val data: List<Event>? = null,
    )

    data class Event(
        @JsonProperty("time1") val time1: String? = null,
        @JsonProperty("time2") val time2: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("play_event_direct_url") val playEventDirectUrl: String? = null,
    )

    data class SourceResponse(
        @JsonProperty("src") val src: String? = null,
    )
}
