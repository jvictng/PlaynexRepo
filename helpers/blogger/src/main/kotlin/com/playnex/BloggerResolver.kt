package com.playnex

import com.lagradost.cloudstream3.app

/**
 * Resolvedor do player Blogger (googlevideo), comum a mais de uma extensão.
 *
 * A página `blogger.com/video.g?token=` traz as URLs do `googlevideo`; o `itag` identifica
 * a qualidade do stream. O mapa de itags é do domínio do googlevideo, então fica junto daqui.
 */
object BloggerResolver {
    const val DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/136 Safari/537.36"

    private val tokenRegex = Regex("blogger\\.com/video\\.g\\?token=([A-Za-z0-9_\\-]+)")
    private val googlevideo = Regex("https?://[^\"'\\s]*googlevideo\\.com/videoplayback[^\"'\\s]*")
    private val itagParam = Regex("[?&]itag=(\\d+)")

    // itag do googlevideo -> qualidade (p)
    private val itagQuality = mapOf(
        37 to 1080, 46 to 1080, 22 to 720, 45 to 720, 59 to 480,
        44 to 480, 35 to 480, 18 to 360, 43 to 360, 34 to 360, 36 to 240, 13 to 240, 5 to 240,
    )

    data class Stream(val url: String, val quality: Int)

    /** Token do Blogger dentro de um HTML (iframe, src ou texto). */
    fun tokenOf(html: String): String? = tokenRegex.find(html)?.groupValues?.get(1)

    /** Resolve o token na página do video.g: um stream por itag, do melhor para o pior. */
    suspend fun resolve(bloggerUrl: String, referer: String): List<Stream> {
        val page = runCatching {
            app.get(
                bloggerUrl,
                headers = mapOf("User-Agent" to DESKTOP_UA, "Referer" to referer),
            ).text
        }.getOrNull() ?: return emptyList()
        val text = page
            .replace("&quot;", "\"")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\", "")
        val streams = LinkedHashMap<String, Stream>()
        for (match in googlevideo.findAll(text)) {
            val url = match.value
            // sem itag não toca (a página traz um manifesto application/vnd.yt-ump)
            val itag = itagParam.find(url)?.groupValues?.get(1) ?: continue
            if (streams.containsKey(itag)) continue
            streams[itag] = Stream(url, itagQuality[itag.toIntOrNull()] ?: 0)
        }
        return streams.values.sortedByDescending { it.quality }
    }
}
