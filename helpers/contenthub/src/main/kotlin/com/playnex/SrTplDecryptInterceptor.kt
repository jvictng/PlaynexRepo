package com.playnex

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import android.util.Base64
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Compartilhado pelas extensões da plataforma contenthub (Dramas Love, Cine Animes).
 * Intercepta as respostas do player:
 *  - playlist JSON ({ "results": [ { "href" } ] }) → vira um m3u8 válido
 *  - segmentos sr-tpl → descriptografados para MPEG-TS limpo
 *
 * Formato do segmento:
 *   HTML contendo:
 *     <script type="text/template" id="sr-tpl" data-i="IV_B64URL" data-l="LEN">
 *   + blob (ciphertext AES-256-GCM + 16 bytes auth tag)
 */
class SrTplDecryptInterceptor : Interceptor {

    companion object {
        private val MEDIA_KEY = hexToBytes(
            "24602aa59547fc715a93409a5a7f2b4fe12496a76defa2bd7ba253eda6078f6f"
        )
        private val SR_MARKER = "<script type=\"text/template\" id=\"sr-tpl\"".toByteArray(Charsets.US_ASCII)
        private val TS_MEDIA = "video/mp2t".toMediaType()
        private val M3U8_MEDIA = "application/vnd.apple.mpegurl".toMediaType()
        private const val SEGMENT_SECONDS = "6.0" // duração real não vem no JSON

        private fun hexToBytes(hex: String): ByteArray {
            require(hex.length % 2 == 0)
            return ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val body = response.body ?: return response

        // Só tenta mexer se parecer playlist JSON, HTML/texto ou tiver o marker
        val contentType = body.contentType()?.toString().orEmpty()
        val peekBytes = response.peekBody(64 * 1024).bytes() // até 64KB para achar o marker

        val isPlaylist = looksLikePlaylistJson(peekBytes)
        if (!isPlaylist && !containsMarker(peekBytes) &&
            !contentType.contains("html", ignoreCase = true) &&
            !contentType.contains("text", ignoreCase = true)
        ) {
            return response
        }

        // Body completo
        val full = body.bytes()

        // Playlist JSON → m3u8 virtual
        if (isPlaylist) {
            val m3u8 = try {
                buildM3u8(String(full, Charsets.UTF_8), response.request.url)
            } catch (e: Exception) {
                null
            }
            if (m3u8 != null) {
                return response.newBuilder()
                    .body(m3u8.toResponseBody(M3U8_MEDIA))
                    .header("Content-Type", "application/vnd.apple.mpegurl")
                    .removeHeader("Content-Length") // tamanho mudou
                    .build()
            }
        }

        if (!containsMarker(full)) {
            // Reconstrói response com o body já consumido
            return response.newBuilder()
                .body(full.toResponseBody(body.contentType()))
                .build()
        }

        return try {
            val ts = decryptSrTpl(full)
            response.newBuilder()
                .body(ts.toResponseBody(TS_MEDIA))
                .header("Content-Type", "video/mp2t")
                .removeHeader("Content-Length") // tamanho mudou
                .build()
        } catch (e: Exception) {
            // Se falhar o decrypt, devolve o body original
            response.newBuilder()
                .body(full.toResponseBody(body.contentType()))
                .build()
        }
    }

    /** JSON que começa com "{" e contém a chave "results" (playlist do app). */
    private fun looksLikePlaylistJson(buf: ByteArray): Boolean {
        var i = 0
        while (i < buf.size && buf[i].toInt().toChar().isWhitespace()) i++
        if (i >= buf.size || buf[i] != '{'.code.toByte()) return false
        return String(buf, i, buf.size - i, Charsets.UTF_8).contains("\"results\"")
    }

    /** Monta um m3u8 VOD a partir de { "results": [ { "href": "..." } ] }. */
    private fun buildM3u8(json: String, baseUrl: HttpUrl): String? {
        val results = JSONObject(json).optJSONArray("results") ?: return null
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:10\n")
        sb.append("#EXT-X-MEDIA-SEQUENCE:0\n")
        var count = 0
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            if (item.isNull("href")) continue
            val href = item.optString("href").trim()
            if (href.isEmpty()) continue
            val abs = baseUrl.resolve(href)?.toString() ?: continue
            sb.append("#EXTINF:").append(SEGMENT_SECONDS).append(",\n")
            sb.append(abs).append('\n')
            count++
        }
        if (count == 0) return null
        sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    private fun containsMarker(buf: ByteArray): Boolean {
        if (buf.size < SR_MARKER.size) return false
        outer@ for (i in 0..(buf.size - SR_MARKER.size)) {
            for (j in SR_MARKER.indices) {
                if (buf[i + j] != SR_MARKER[j]) continue@outer
            }
            return true
        }
        return false
    }

    /**
     * Replica a lógica de dramaslove-stream-test.mjs → decryptSrTpl
     */
    fun decryptSrTpl(buf: ByteArray): ByteArray {
        val idx = indexOf(buf, SR_MARKER)
        if (idx < 0) throw IllegalArgumentException("marcador sr-tpl ausente")

        var end = idx
        while (end < buf.size && buf[end] != '>'.code.toByte()) end++
        if (end >= buf.size) throw IllegalArgumentException("header sr-tpl incompleto")

        val header = String(buf, idx, end - idx + 1, Charsets.US_ASCII)
        val mi = Regex("""data-i="([^"]*)"""").find(header)
            ?: throw IllegalArgumentException("data-i ausente")
        val ml = Regex("""data-l="([^"]*)"""").find(header)
            ?: throw IllegalArgumentException("data-l ausente")

        val ivB64 = mi.groupValues[1]
            .replace('-', '+')
            .replace('_', '/')
        val iv = Base64.decode(ivB64, Base64.DEFAULT)
        val len = ml.groupValues[1].trim().toInt()
        if (len <= 0) throw IllegalArgumentException("data-l inválido")

        val start = end + 1
        if (start + len > buf.size) throw IllegalArgumentException("payload truncado")

        val blob = buf.copyOfRange(start, start + len)
        val tag = blob.copyOfRange(blob.size - 16, blob.size)
        val ct = blob.copyOfRange(0, blob.size - 16)

        // Android Cipher AES/GCM: init com IV, setAuthTag, depois doFinal(ciphertext)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(MEDIA_KEY, "AES"),
            GCMParameterSpec(128, iv)
        )
        cipher.updateAAD(ByteArray(0)) // sem AAD no protocolo do app
        // Algumas implementações Android aceitam tag via updateAAD/set; o caminho mais
        // compatível com a maioria das APIs é passar ct+tag no doFinal (Bouncy/Conscrypt).
        // Preferência Android: setAuthTag se disponível via reflection, senão ct+tag.
        return try {
            // API 28+ / Conscrypt: tag no final do input
            cipher.doFinal(ct + tag)
        } catch (_: Exception) {
            // Fallback: alguns providers esperam só ciphertext após init com GCMParameterSpec
            // que já embute o tamanho da tag; tag precisa ser setada à parte em APIs mais novas.
            val c2 = Cipher.getInstance("AES/GCM/NoPadding")
            c2.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(MEDIA_KEY, "AES"),
                GCMParameterSpec(128, iv)
            )
            // Tenta update + doFinal separado (não universal)
            c2.update(ct)
            c2.doFinal(tag)
        }
    }

    private fun indexOf(data: ByteArray, pattern: ByteArray): Int {
        outer@ for (i in 0..(data.size - pattern.size)) {
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) continue@outer
            }
            return i
        }
        return -1
    }

}
