package com.playnex.reidoscanais

import android.util.Base64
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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder

private const val CATEGORY_PREFIX = "cat:"
private const val EVENTS_KEY = "eventos"
private const val CHANNEL_CACHE_MS = 60_000L

// Player limpo: a página /tv/<slug>.html carrega o data-c; o HLS vive em livestream.pics
private const val PLAYER_BASE = "https://temperosdatia.site"

// O player só responde com o Referer de um domínio do embed (o padrão basta para canal e evento)
private const val EMBED_REFERER = "https://rdcanais.pro/"

private const val BROWSER_UA =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"

private const val JSON_ACCEPT = "application/json"

/**
 * Provider Rei dos Canais (reidoscanais.love) para CloudStream: TV ao vivo e eventos de esporte.
 *
 * API pública do site (api.reidoscanais.love):
 *  - /channels: canais ({id, name, logo_url, category, embeds, epg})
 *  - /channels/{slug}: detalhe do canal (mesmo formato; 404 para evento)
 *  - /sports: eventos ({title, poster, competition, status, embeds})
 *  - /search?q=: busca ({data: {channels: [...]}})
 *
 * Cada canal/evento tem embeds (ex.: https://rdcanais.pro/<slug>), mas o vídeo não sai do embed:
 * ele abre o player limpo https://temperosdatia.site/tv/<slug>.html, cujo `data-c` é o texto
 * invertido de um JSON em base64 ({"u": ["https://livestream.pics/.../index.m3u8"], ...}).
 * O manifesto exige o Referer do player, e os segmentos vêm com nome .png/.js/.webp e
 * content-type de imagem, mas são MPEG-TS (disfarce anti-hotlink): é HLS normal.
 */
class ReiDosCanaisProvider : MainAPI() {
    override var mainUrl = "https://reidoscanais.love"
    override var name = "ReiDosCanais"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Live)

    private val api = "https://api.reidoscanais.love"

    // Uma fileira por categoria da API + os eventos ao vivo.
    // Cards horizontais: os logos dos canais ficam melhores em paisagem.
    override val mainPage = mainPageOf(
        mainPage("${CATEGORY_PREFIX}Canais Abertos", "Canais Abertos", horizontalImages = true),
        mainPage("${CATEGORY_PREFIX}Documentários", "Documentários", horizontalImages = true),
        mainPage("${CATEGORY_PREFIX}Entretenimento", "Entretenimento", horizontalImages = true),
        mainPage("${CATEGORY_PREFIX}Esportes", "Esportes", horizontalImages = true),
        mainPage("${CATEGORY_PREFIX}Filmes e Séries", "Filmes e Séries", horizontalImages = true),
        mainPage("${CATEGORY_PREFIX}Infantil", "Infantil", horizontalImages = true),
        mainPage("${CATEGORY_PREFIX}Notícias", "Notícias", horizontalImages = true),
        mainPage(EVENTS_KEY, "Eventos ao vivo", horizontalImages = true),
    )

    private var channelsCache: List<Channel>? = null
    private var channelsCacheAt = 0L
    private val channelsLock = Any()

    /** Catálogo de canais, em cache por 60 s (as 8 fileiras pedem ao mesmo tempo). */
    private suspend fun channels(): List<Channel> {
        synchronized(channelsLock) {
            val cached = channelsCache
            if (cached != null && System.currentTimeMillis() - channelsCacheAt < CHANNEL_CACHE_MS) {
                return cached
            }
        }
        val fresh = parseJson<ChannelsResponse>(apiGet("/channels"))?.data.orEmpty()
        synchronized(channelsLock) {
            // Lista vazia pode ser falha da API: não prende no cache
            if (fresh.isNotEmpty()) {
                channelsCache = fresh
                channelsCacheAt = System.currentTimeMillis()
            }
        }
        return fresh
    }

    private var sportsCache: List<SportEvent>? = null
    private var sportsCacheAt = 0L
    private val sportsLock = Any()

    /** Eventos esportivos, em cache por 60 s (a fileira e o load usam). */
    private suspend fun sports(): List<SportEvent> {
        synchronized(sportsLock) {
            val cached = sportsCache
            if (cached != null && System.currentTimeMillis() - sportsCacheAt < CHANNEL_CACHE_MS) {
                return cached
            }
        }
        val fresh = runCatching { parseJson<SportsResponse>(apiGet("/sports"))?.data.orEmpty() }
            .getOrDefault(emptyList())
        synchronized(sportsLock) {
            if (fresh.isNotEmpty()) {
                sportsCache = fresh
                sportsCacheAt = System.currentTimeMillis()
            }
        }
        return fresh
    }

    private suspend fun apiGet(path: String): String =
        app.get("$api$path", headers = mapOf("Accept" to JSON_ACCEPT)).text

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request, emptyList(), false)
        val items = when {
            request.data == EVENTS_KEY -> events()
            request.data.startsWith(CATEGORY_PREFIX) -> {
                val category = request.data.removePrefix(CATEGORY_PREFIX)
                channels().filter { it.category == category }.mapNotNull { it.toSearchResponse() }
            }
            else -> emptyList()
        }
        return newHomePageResponse(request, items, false)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val result = runCatching {
            parseJson<SearchApiResponse>(apiGet("/search?q=$encoded"))?.data
        }.getOrNull()
        // API fora do ar: filtra o catálogo em cache pelo nome
        val channels = result?.channels.orEmpty().ifEmpty {
            runCatching { channels() }.getOrDefault(emptyList())
                .filter { it.name?.contains(query, ignoreCase = true) == true }
        }
        return channels.mapNotNull { it.toSearchResponse() } +
            result?.events.orEmpty().mapNotNull { it.toSearchResponse() }
    }

    private fun Channel.toSearchResponse(): SearchResponse? {
        val channelName = name ?: return null
        val embed = embeds?.firstOrNull()?.embedUrl ?: return null
        return newLiveSearchResponse(channelName, embed, TvType.Live) {
            this.posterUrl = logoUrl
        }
    }

    private fun SportEvent.toSearchResponse(): SearchResponse? {
        val embed = embeds?.firstOrNull()?.embedUrl ?: return null
        val eventTitle = title?.takeIf { it.isNotBlank() } ?: return null
        return newLiveSearchResponse(eventTitle, embed, TvType.Live) {
            this.posterUrl = poster
        }
    }

    private suspend fun events(): List<SearchResponse> =
        sports().filter { it.status == "live" }.mapNotNull { it.toSearchResponse() }

    override suspend fun load(url: String): LoadResponse? {
        val slug = slugOf(url)
        if (slug.isBlank()) return null
        // Evento esportivo não está em /channels (404): busca em /sports
        val channel = runCatching { channel(slug) }.getOrNull()
        val event = if (channel == null) {
            runCatching {
                sports().firstOrNull { ev -> ev.embeds?.any { slugOf(it.embedUrl ?: "") == slug } == true }
            }.getOrNull()
        } else null
        val epg = channel?.epg
        val plot = listOfNotNull(
            epg?.current?.title?.takeIf { it.isNotBlank() }?.let { "Agora: $it" },
            epg?.next?.title?.takeIf { it.isNotBlank() }?.let { "A seguir: $it" },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
            ?: channel?.description?.takeIf { it.isNotBlank() }
            ?: event?.description?.takeIf { it.isNotBlank() }
            ?: event?.competition?.takeIf { it.isNotBlank() }

        // Não resolve o HLS aqui: a URL do manifesto é assinada e expira, então só no loadLinks
        val response = newLiveStreamLoadResponse(
            channel?.name ?: event?.title?.takeIf { it.isNotBlank() } ?: slug,
            url,
            "$PLAYER_BASE/tv/$slug.html",
        )
        response.plot = plot
        response.posterUrl = channel?.logoUrl ?: event?.poster
        return response
    }

    private suspend fun channel(slug: String): Channel? {
        val res = app.get("$api/channels/$slug", headers = mapOf("Accept" to JSON_ACCEPT))
        if (res.code == 200) return parseJson<ChannelResponse>(res.text)?.data
        // Dois canais têm id diferente do slug do embed (canal-brasil/canalbrasil, globo/globosp);
        // evento esportivo não casa com nenhum e fica com o slug como título
        return runCatching { channels().firstOrNull { slugOf(it.embeds?.firstOrNull()?.embedUrl ?: "") == slug } }
            .getOrNull()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val manifests = when {
            data.startsWith(PLAYER_BASE) -> manifestsFromPlayer(data)
            data.contains(".m3u8", ignoreCase = true) -> listOf(data)
            // Veio o embed (cast/retomada): monta a página do player pelo slug
            else -> manifestsFromPlayer("$PLAYER_BASE/tv/${slugOf(data)}.html")
        }
        if (manifests.isEmpty()) return false
        for (manifest in manifests) {
            callback.invoke(
                newExtractorLink(name, name, manifest) {
                    this.type = ExtractorLinkType.M3U8
                    this.quality = Qualities.Unknown.value
                    // O CDN do HLS recusa sem o Referer do player
                    this.referer = "$PLAYER_BASE/"
                }
            )
        }
        return true
    }

    /** Abre a página do player e devolve as URLs de HLS do data-c. */
    private suspend fun manifestsFromPlayer(pageUrl: String): List<String> {
        val doc = app.get(
            pageUrl,
            headers = mapOf("Referer" to EMBED_REFERER, "User-Agent" to BROWSER_UA),
        ).document
        val dataC = doc.selectFirst("[data-c]")?.attr("data-c")?.takeIf { it.isNotBlank() }
            ?: return emptyList()
        return decodeManifests(dataC)
    }

    /** data-c = texto invertido de um JSON em base64; o campo "u" traz os manifestos. */
    private fun decodeManifests(dataC: String): List<String> {
        val reversed = dataC.reversed()
        val padded = reversed + "=".repeat((4 - reversed.length % 4) % 4)
        val bytes = runCatching { Base64.decode(padded, Base64.DEFAULT) }.getOrNull()
            ?: return emptyList()
        return runCatching { parseJson<PlayerData>(String(bytes, Charsets.UTF_8))?.u }
            .getOrNull().orEmpty().filter { it.startsWith("http") }
    }

    private fun slugOf(url: String): String =
        url.trimEnd('/').substringAfterLast('/').substringBefore('?').substringBefore('#')

    // --- modelos ---

    data class ChannelsResponse(
        @JsonProperty("success") val success: Boolean? = null,
        @JsonProperty("data") val data: List<Channel>? = null,
    )

    data class ChannelResponse(
        @JsonProperty("data") val data: Channel? = null,
    )

    data class Channel(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("logo_url") val logoUrl: String? = null,
        @JsonProperty("category") val category: String? = null,
        @JsonProperty("embeds") val embeds: List<Embed>? = null,
        @JsonProperty("epg") val epg: Epg? = null,
    )

    data class Embed(
        @JsonProperty("provider") val provider: String? = null,
        @JsonProperty("quality") val quality: String? = null,
        @JsonProperty("embed_url") val embedUrl: String? = null,
    )

    data class Epg(
        @JsonProperty("current") val current: EpgProgram? = null,
        @JsonProperty("next") val next: EpgProgram? = null,
    )

    data class EpgProgram(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("formatted_time") val formattedTime: String? = null,
    )

    data class SportsResponse(
        @JsonProperty("data") val data: List<SportEvent>? = null,
    )

    data class SportEvent(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("category") val category: String? = null,
        @JsonProperty("competition") val competition: String? = null,
        @JsonProperty("start_time") val startTime: String? = null,
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("embeds") val embeds: List<Embed>? = null,
    )

    data class SearchApiResponse(
        @JsonProperty("data") val data: SearchData? = null,
    )

    data class SearchData(
        @JsonProperty("channels") val channels: List<Channel>? = null,
        @JsonProperty("events") val events: List<SportEvent>? = null,
    )

    data class PlayerData(
        @JsonProperty("u") val u: List<String>? = null,
    )
}
