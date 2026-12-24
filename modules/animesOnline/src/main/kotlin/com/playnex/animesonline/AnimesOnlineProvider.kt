package com.playnex.animesonline

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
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
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

private const val BROWSER_UA =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

// O site não tem temporadas: listas longas de uma temporada são divididas em abas de 25
private const val EPISODES_PER_SEASON = 25

/**
 * Provider Animes Online para CloudStream (animesonline.io, WordPress).
 *
 * Rotas:
 *  - catálogo/busca: /wp-json/wp/v2/anime?search=<termo>&page=N (REST API aberta)
 *  - título: /anime/<slug>/ com a lista de episódios (li[data-episode-id])
 *  - episódio: /<id>/ com iframe do host anidrive.click/token/<token>
 *
 * O player do AniDrive entrega um script ofuscado (atob + XOR) que monta o
 * AniDrivePlayerConfig com as fontes HLS em static.anidrive.click. A decodificação
 * é feita em Kotlin (decodeAnidriveSources), sem WebView.
 */
class AnimesOnlineProvider : MainAPI() {
    override var mainUrl = "https://animesonline.io"
    override var name = "AnimesOnline"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.TvSeries, TvType.Movie)

    private val api = "$mainUrl/wp-json/wp/v2"
    private val iframeSrc = Regex("<iframe[^>]+src=\"([^\"]+)\"")
    private val anyNumber = Regex("\\d+")
    private val anidriveCall = Regex(
        """\(\s*(\[\s*"[^"]*"(?:\s*,\s*"[^"]*")*\s*\])\s*,\s*(\[\s*\d+(?:\s*,\s*\d+)*\s*\])\s*,\s*"([^"]*)"\s*\)""",
    )
    private val quoted = Regex("\"([^\"]*)\"")
    private val sourcesField = Regex(""""sources"\s*:\s*(\[[^\]]*\])""")

    // Seções da home do site usadas no app (na ordem do site)
    override val mainPage = mainPageOf(
        "popular" to "Popular Hoje",
        "dublados" to "Dublados Recentes",
        "legendados" to "Legendados Recentes",
        "filmes" to "Últimos Filmes",
        "recomendacao" to "Recomendação",
    )

    // Cache da home: as 5 seções saem do mesmo HTML, válido por 10 minutos
    @Volatile
    private var homeDoc: Document? = null

    @Volatile
    private var homeDocAt = 0L
    private val homeCacheMs = 10 * 60_000L

    // Cache curto do load(): o hero chama o mesmo anime várias vezes (ele aparece em várias fileiras)
    private val loadCache = HashMap<String, Pair<LoadResponse, Long>>()
    private val loadCacheMs = 60_000L

    private suspend fun homeDocument(): Document {
        val cached = homeDoc
        if (cached != null && System.currentTimeMillis() - homeDocAt < homeCacheMs) return cached
        val doc = app.get(mainUrl).document
        // Só guarda uma home válida (página de erro/desafio pode vir com HTTP 200)
        val headings = doc.select("h2, h3").map { it.text().trim() }.toSet()
        if (mainPage.any { it.name in headings }) {
            homeDoc = doc
            homeDocAt = System.currentTimeMillis()
        }
        return doc
    }

    private suspend fun wpAnimes(page: Int, query: String? = null): List<WpPost> {
        val q = if (query.isNullOrBlank()) "" else "&search=" + URLEncoder.encode(query, "UTF-8")
        val text = app.get("$api/anime?orderby=date&order=desc&per_page=20&page=$page$q").text
        return runCatching { parseJson<List<WpPost>>(text) }.getOrNull().orEmpty()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request, emptyList(), false)
        val doc = homeDocument()
        val heading = doc.select("h2, h3").firstOrNull { it.text().trim() == request.name }
        val box = heading?.closest("div.bixbox")
        val items = box?.select("article.bs")?.mapNotNull { it.toCard() }.orEmpty()
        return newHomePageResponse(request, items, false)
    }

    /** Card da home do site (article.bs) -> item de busca com capa. */
    private fun Element.toCard(): SearchResponse? {
        val anchor = select("a[href]").firstOrNull { it.attr("href").contains("/anime/") } ?: return null
        val href = anchor.attr("href").let { if (it.startsWith("/")) "$mainUrl$it" else it }
        val cardTitle = anchor.attr("title").takeIf { it.isNotBlank() }
            ?: anchor.selectFirst("h2")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val img: Element? = anchor.selectFirst("img") ?: selectFirst("img")
        val poster: String? = img?.attr("src")?.takeIf { it.isNotBlank() }
            ?: img?.attr("data-src")?.takeIf { it.isNotBlank() }
        // Selos do card: Dub = dublado, Sub = legendado (os dois = dual)
        val badges = select("span.sb").flatMap { it.classNames() }
        return newAnimeSearchResponse(cardTitle, href, TvType.Anime) {
            this.posterUrl = poster
            addDubStatus(
                dubExist = badges.any { it.equals("Dub", true) },
                subExist = badges.any { it.equals("Sub", true) },
            )
        }
    }

    override suspend fun search(query: String): List<SearchResponse>? =
        wpAnimes(1, query).mapNotNull { it.toSearchResponse() }

    private fun WpPost.toSearchResponse(): SearchResponse? {
        val postTitle = title?.rendered?.takeIf { it.isNotBlank() } ?: return null
        val link = link ?: return null
        return newAnimeSearchResponse(postTitle, link, TvType.Anime) { }
    }

    override suspend fun load(url: String): LoadResponse? {
        synchronized(loadCache) {
            loadCache[url]?.takeIf { System.currentTimeMillis() - it.second < loadCacheMs }?.let { return it.first }
        }
        val doc = app.get(url).document
        val title = doc.selectFirst("h1.entry-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content") ?: return null
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")
        val tags = doc.select("a[href*=/genres/]").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()

        // Par (link, número) por episódio, numa passada só: o número é o último do texto
        // (ex.: "Yuru Camp 3 Dublado 12 Assistir") e o índice do map bate com esta lista.
        val entries = doc.select("li[data-episode-id]").mapNotNull { li ->
            val href = li.selectFirst("a[href]")?.attr("href") ?: return@mapNotNull null
            val number = anyNumber.findAll(li.text()).lastOrNull()?.value?.toIntOrNull()
            (if (href.startsWith("http")) href else "$mainUrl$href") to number
        }
        // Só divide em temporadas quando a numeração é única (anime de uma temporada só):
        // números repetidos = temporadas misturadas na lista do site, e a divisão criaria abas erradas.
        val numbers = entries.mapNotNull { it.second }
        val split = numbers.size == entries.size &&
            numbers.size > EPISODES_PER_SEASON &&
            numbers.toSet().size == numbers.size
        val episodes = entries.mapIndexed { index, (href, number) ->
            newEpisode(href) {
                this.name = number?.let { "Episódio $it" } ?: "Episódio ${index + 1}"
                this.season = if (split && number != null) (number - 1) / EPISODES_PER_SEASON + 1 else 1
                this.episode = number
            }
        }
        if (episodes.isEmpty()) return null

        // O og:image do site é o logo genérico; a capa do título é img.wp-post-image
        val cover: Element? = doc.selectFirst("img.wp-post-image")
        val poster: String? = cover?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            ?: cover?.attr("data-src")?.takeIf { it.isNotBlank() }

        val response = newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            // O áudio aparece no título ("Dublado"/"Legendado")
            val dubbed = !title.contains("Legendado", ignoreCase = true)
            addEpisodes(if (dubbed) DubStatus.Dubbed else DubStatus.Subbed, episodes)
        }
        synchronized(loadCache) {
            loadCache.entries.removeAll { System.currentTimeMillis() - it.value.second >= loadCacheMs }
            loadCache[url] = response to System.currentTimeMillis()
        }
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodePage = app.get(data).text
        val iframe = iframeSrc.findAll(episodePage).map { it.groupValues[1] }
            .firstOrNull { it.contains("anidrive") } ?: return false

        // O AniDrive exige Referer + Accept + Sec-Fetch-*; sem isso responde 403.
        val player = app.get(
            iframe,
            headers = mapOf(
                "Referer" to data,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Sec-Fetch-Dest" to "iframe",
                "Sec-Fetch-Mode" to "navigate",
                "Sec-Fetch-Site" to "cross-site",
            ),
        ).text
        val sources = decodeAnidriveSources(player)

        var emitted = 0
        sources.forEach { source ->
            val file = source.file?.takeIf { it.isNotBlank() } ?: return@forEach
            callback.invoke(
                newExtractorLink(name, name, file) {
                    this.referer = "https://anidrive.click/"
                    // As duas fontes do AniDrive (720p/360p) só se distinguem pelo label
                    this.quality = qualityOf(source.label)
                    // O googlevideo recusa o UA do okhttp; o ExoPlayer usa este UA de navegador
                    this.headers = mapOf("User-Agent" to BROWSER_UA)
                    this.type = if (source.type == "hls" || file.contains(".m3u8")) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    }
                }
            )
            emitted++
        }
        return emitted > 0
    }

    private fun qualityOf(label: String?): Int = when (label?.trim()?.lowercase()) {
        "1080p" -> Qualities.P1080.value
        "720p" -> Qualities.P720.value
        "480p" -> Qualities.P480.value
        "360p" -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    /**
     * Decodifica o script do player: array de trechos base64, lista de índices e
     * chave base64; junta os índices, Base64 e XOR com a chave, e lê o array
     * "sources" do AniDrivePlayerConfig.
     */
    private fun decodeAnidriveSources(html: String): List<AnidriveSource> {
        for (call in anidriveCall.findAll(html)) {
            val array = quoted.findAll(call.groupValues[1]).map { it.groupValues[1] }.toList()
            val indexes = anyNumber.findAll(call.groupValues[2]).map { it.value.toInt() }.toList()
            val key = base64(call.groupValues[3]) ?: continue
            if (key.isEmpty()) continue
            val joined = indexes.mapNotNull { array.getOrNull(it) }.joinToString("")
            val raw = base64(joined) ?: continue
            val bytes = ByteArray(raw.size) { i -> (raw[i].toInt() xor key[i % key.size].toInt()).toByte() }
            val text = String(bytes, Charsets.UTF_8)
            val sourcesJson = sourcesField.find(text)?.groupValues?.get(1) ?: continue
            val sources = runCatching { parseJson<List<AnidriveSource>>(sourcesJson) }.getOrNull()
            if (!sources.isNullOrEmpty()) return sources
        }
        return emptyList()
    }

    private fun base64(value: String): ByteArray? {
        val padded = value + "=".repeat((4 - value.length % 4) % 4)
        return runCatching { Base64.decode(padded, Base64.DEFAULT) }.getOrNull()
    }

    // --- modelos ---

    data class WpTitle(
        @JsonProperty("rendered") val rendered: String? = null,
    )

    data class WpPost(
        @JsonProperty("id") val id: Int? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("link") val link: String? = null,
        @JsonProperty("title") val title: WpTitle? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnidriveSource(
        @JsonProperty("file") val file: String? = null,
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("type") val type: String? = null,
    )
}
