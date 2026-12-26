package com.playnex.reidosembeds

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document

private const val BROWSER_UA =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"

private const val API_URL = "https://reidosembeds.lat/api/channels"

// No player: const src = "https://<cdn>.lat/stream/<id>/error.txt" (o error.txt é HLS ao vivo)
private val SRC = Regex("const\\s+src\\s*=\\s*\"([^\"]+)\"")

@JsonIgnoreProperties(ignoreUnknown = true)
data class RdChannel(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("logo_url") val logoUrl: String? = null,
    @JsonProperty("preview_url") val previewUrl: String? = null,
    @JsonProperty("embed_url") val embedUrl: String? = null,
    @JsonProperty("category") val category: String? = null,
    @JsonProperty("is_active") val isActive: Boolean? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class RdApiResponse(
    @JsonProperty("success") val success: Boolean? = null,
    @JsonProperty("data") val data: List<RdChannel>? = null,
)

private val mapper = jacksonObjectMapper()

/**
 * Provider Rei dos Embeds (reidosembeds.lat) para CloudStream: canais de TV ao vivo (PT-BR).
 *
 * O catálogo vem da API JSON /api/channels (id, nome, categoria, logo, embed_url).
 * Cada card aponta para o player https://<dominio>/<id>, onde o domínio é selecionado
 * pelo usuário nas configurações do provider (openSettings). O player entrega o
 * manifesto HLS ao vivo em `const src = "..."` (o nome error.txt é disfarce:
 * o conteúdo é application/vnd.apple.mpegurl com segmentos .ts).
 *
 * Fonte dos mesmos canais do BRFlixTV (mesmos domínios v1.rdembed.online e reidosembeds.lat);
 * pode haver sobreposição de canais entre os dois providers.
 */
class ReiDosEmbedsProvider : MainAPI() {
    override var mainUrl = "https://reidosembeds.lat"
    override var name = "Rei dos Embeds"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Live)

    // Uma fileira por categoria da API, na ordem em que aparecem no site.
    private val categories = listOf(
        "Variedades", "Séries", "Realitys", "Canais Abertos", "Esportes", "Notícias",
        "Infantil", "Filmes", "Documentários", "Adulto", "Desenhos", "MiamiTV", "Geral",
        "Inglês", "24 Horas",
    )

    override val mainPage = categories.map { cat ->
        com.lagradost.cloudstream3.mainPage(cat, cat, horizontalImages = true)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return com.lagradost.cloudstream3.newHomePageResponse(request, emptyList(), false)
        val catChannels = channels().filter { it.category == request.data }
        return com.lagradost.cloudstream3.newHomePageResponse(request, catChannels.map { it.toSearchResponse() }, false)
    }

    override suspend fun search(query: String): List<SearchResponse>? =
        channels()
            .filter { it.name?.lowercase()?.contains(query.lowercase()) == true }
            .map { it.toSearchResponse() }

    private suspend fun channels(): List<RdChannel> {
        val text = app.get(API_URL, headers = mapOf("User-Agent" to BROWSER_UA)).text
        return mapper.readValue<RdApiResponse>(text).data.orEmpty()
    }

    /** Extrai o ID do canal do embed_url (último segmento do path). */
    private fun channelId(embedUrl: String?): String? =
        embedUrl?.let { url ->
            val path = url.substringAfterLast('/')
            path.takeIf { it.isNotEmpty() }
        }

    /** Constrói a URL do player usando o domínio selecionado pelo usuário. */
    private fun playerUrl(channel: RdChannel): String? {
        val id = channelId(channel.embedUrl) ?: return null
        val domain = DomainPrefs.selectedDomain
        return "https://$domain/$id"
    }

    /** Card do canal -> canal ao vivo (URL do player com domínio selecionado). */
    private fun RdChannel.toSearchResponse(): SearchResponse {
        val url = playerUrl(this) ?: return newLiveSearchResponse(name ?: id ?: "Canal", "", TvType.Live)
        return newLiveSearchResponse(name ?: id ?: "Canal", url, TvType.Live) {
            this.posterUrl = logoUrl.orEmpty()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = playerDocument(url)
        val src: String = SRC.find(doc.html())?.groupValues?.get(1)?.let { normalizeSrc(it) }
            ?: return null
        val title: String = doc.title().trim().takeIf { it.isNotBlank() }
            ?: url.substringAfterLast('/')
        val response = newLiveStreamLoadResponse(title, url, src)
        response.posterUrl = channels().firstOrNull { playerUrl(it) == url }?.logoUrl.orEmpty()
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val src: String = when {
            SRC.containsMatchIn(data) -> SRC.find(data)?.groupValues?.get(1) ?: return false
            else -> data
        }
        callback.invoke(
            newExtractorLink(name, name, src) {
                this.quality = Qualities.Unknown.value
                this.headers = mapOf("User-Agent" to BROWSER_UA)
                this.type = ExtractorLinkType.M3U8
            }
        )
        return true
    }

    private suspend fun playerDocument(url: String): Document =
        app.get(url, headers = mapOf("Referer" to "$mainUrl/", "User-Agent" to BROWSER_UA)).document

    private fun normalizeSrc(src: String): String {
        val url = src.replace("\\/", "/")
        return if (url.startsWith("//")) "https:$url" else url
    }
}
