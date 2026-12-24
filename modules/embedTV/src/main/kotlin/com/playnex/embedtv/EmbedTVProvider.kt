package com.playnex.embedtv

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
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.Normalizer

private const val BROWSER_UA =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
private const val HOME_CACHE_MS = 60_000L

// Miniaturas dos canais (a home usa a mesma origem)
private const val IMAGE_HOST = "https://img.faz-o-eli.online"

// No player: const src = "https://<cdn>.lat/stream/<id>/error.txt" (o error.txt é HLS ao vivo)
private val SRC = Regex("const\\s+src\\s*=\\s*\"([^\"]+)\"")
private val DIACRITICS = Regex("\\p{M}+")

/**
 * Provider EmbedTV (embedtv.my) para CloudStream: canais de TV ao vivo (PT-BR).
 *
 * A home é uma página única com <section> e <h2> por categoria; cada card é um
 * <article data-id="<slug>"> que aponta para o player https://e.ebtv2.lat/<slug>.
 * O player entrega o manifesto HLS ao vivo em `const src = "..."` (o nome
 * error.txt é disfarce: o conteúdo é application/vnd.apple.mpegurl com segmentos .ts).
 * A busca do site é filtro no navegador, então aqui filtramos os canais pelo nome.
 */
class EmbedTVProvider : MainAPI() {
    override var mainUrl = "https://embedtv.my"
    override var name = "EmbedTV"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Live)

    // Player de cada canal (o card da home aponta para cá)
    private val playerUrl = "https://e.ebtv2.lat"

    // Uma fileira por seção do site, na ordem em que aparecem na home.
    // Cards horizontais: as miniaturas dos canais (prev.png) são 16:9.
    override val mainPage = mainPageOf(
        mainPage("Eventos", "Eventos", horizontalImages = true),
        mainPage("A Fazenda 18", "A Fazenda 18", horizontalImages = true),
        mainPage("Esportes", "Esportes", horizontalImages = true),
        mainPage("Infantil", "Infantil", horizontalImages = true),
        mainPage("Documentarios", "Documentários", horizontalImages = true),
        mainPage("Filmes e Séries", "Filmes e Séries", horizontalImages = true),
        mainPage("Noticias", "Notícias", horizontalImages = true),
        mainPage("Abertos", "Abertos", horizontalImages = true),
        mainPage("Variedades", "Variedades", horizontalImages = true),
        mainPage("Portugal", "Portugal", horizontalImages = true),
    )

    // A home é uma só página: todas as seções e a busca saem do mesmo HTML (cache de 60 s)
    private var homeDoc: Document? = null
    private var homeDocAt = 0L
    // As 10 fileiras pedem a home ao mesmo tempo: um fetch só por vez
    private val homeLock = Any()

    private suspend fun homeDocument(): Document {
        synchronized(homeLock) {
            val cached = homeDoc
            if (cached != null && System.currentTimeMillis() - homeDocAt < HOME_CACHE_MS) return cached
        }
        val doc: Document = app.get(mainUrl, headers = mapOf("User-Agent" to BROWSER_UA)).document
        // Guarda por 60 s mesmo se a página vier inválida (desafio/erro): o TTL curto evita 10 GETs seguidos
        synchronized(homeLock) {
            homeDoc = doc
            homeDocAt = System.currentTimeMillis()
        }
        return doc
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request, emptyList(), false)
        return newHomePageResponse(request, homeDocument().section(request.data), false)
    }

    /** Canais de uma seção da home: h2 -> <section> -> cards, sem repetir o mesmo canal. */
    private fun Document.section(sectionName: String): List<SearchResponse> {
        val container: Element = select("h2").filter { it.matchesSection(sectionName) }
            .firstNotNullOfOrNull { it.closest("section") } ?: return emptyList()
        return container.select("article[data-id]").mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
    }

    private fun Element.matchesSection(sectionName: String): Boolean {
        val text = text().key()
        val wanted = sectionName.key()
        return text == wanted || text.contains(wanted)
    }

    /** "Notícias" e "Noticias" casam: compara sem acento e sem caixa. */
    private fun String.key(): String =
        Normalizer.normalize(this, Normalizer.Form.NFD).replace(DIACRITICS, "").trim().lowercase()

    override suspend fun search(query: String): List<SearchResponse>? =
        homeDocument().select("article[data-id]")
            .mapNotNull { it.toSearchResponse() }
            .filter { it.name.key().contains(query.key()) }
            .distinctBy { it.url }

    /** Card da home (article[data-id]) -> canal ao vivo. */
    private fun Element.toSearchResponse(): SearchResponse? {
        val slug: String = attr("data-id").takeIf { it.isNotBlank() } ?: return null
        // A miniatura do canal é o primeiro img com o slug; eventos só têm escudos de time
        val img: Element? = thumb(slug)
        val channelName: String = attr("data-busca").takeIf { it.isNotBlank() }
            ?: img?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: slug
        return newLiveSearchResponse(channelName, "$playerUrl/$slug", TvType.Live) {
            this.posterUrl = poster(slug, img)
        }
    }

    /** Miniatura do canal no card: primeiro img com o slug; eventos só têm escudos de time. */
    private fun Element.thumb(slug: String): Element? =
        select("img").firstOrNull { it.attr("src").contains("/$slug") } ?: selectFirst("img")

    /** URL da miniatura do card, com fallback na convenção <slug>.prev.png. */
    private fun Element.poster(slug: String, img: Element? = null): String {
        val rawPoster: String = (img ?: thumb(slug))?.attr("src")?.takeIf { it.isNotBlank() }
            ?: "$IMAGE_HOST/$slug.prev.png"
        return when {
            rawPoster.startsWith("//") -> "https:$rawPoster"
            rawPoster.startsWith("/") -> "$mainUrl$rawPoster"
            else -> rawPoster
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = playerDocument(url)
        val src: String = SRC.find(doc.html())?.groupValues?.get(1)?.let { normalizeSrc(it) }
            ?: return null
        val heading: Element? = doc.selectFirst("h1")
        val slug = url.substringAfterLast('/')
        // A página do player não tem <title> nem <h1>: o nome e a capa vêm do card da home
        val card = runCatching { homeCard(slug) }.getOrNull()
        val title: String = heading?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().trim().takeIf { it.isNotBlank() }
            ?: card?.attr("data-busca")?.takeIf { it.isNotBlank() }
            ?: slug
        val response = newLiveStreamLoadResponse(title, url, src)
        // O hero usa o poster do load(); sem card, a convenção <slug>.prev.png
        response.posterUrl = card?.poster(slug) ?: "$IMAGE_HOST/$slug.prev.png"
        return response
    }

    private suspend fun homeCard(slug: String): Element? =
        homeDocument().select("article[data-id]").firstOrNull { it.attr("data-id") == slug }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // O load já entrega o manifesto em data; se vier a página do player, extrai o src aqui.
        val src: String = when {
            SRC.containsMatchIn(data) -> SRC.find(data)?.groupValues?.get(1) ?: return false
            data.startsWith(playerUrl) && !data.contains("/stream/") ->
                SRC.find(playerDocument(data).html())?.groupValues?.get(1) ?: return false
            else -> data
        }
        callback.invoke(
            newExtractorLink(name, name, src) {
                this.quality = Qualities.Unknown.value
                // O CDN pode recusar o UA do okhttp (como no BRFlixTV): manda UA de navegador
                this.headers = mapOf("User-Agent" to BROWSER_UA)
                // HLS ao vivo, mesmo quando a URL termina em .txt (error.txt é disfarce)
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
