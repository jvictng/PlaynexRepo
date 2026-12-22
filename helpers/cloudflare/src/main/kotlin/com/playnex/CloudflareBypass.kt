package com.playnex

import android.app.Dialog
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebView
import android.view.ViewGroup
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import com.lagradost.api.Log

/**
 * Bypass do Cloudflare compartilhado entre extensões.
 *
 * Guarda o cookie (cf_clearance etc.) e o User-Agent da WebView nas preferências - o
 * cf_clearance vale para o par IP + User-Agent, então os dois andam juntos - e monta os
 * headers usados nas requisições do provider.
 */
object CloudflareBypass {
    private const val TAG = "CloudflareBypass"
    private const val PREFS = "cloudflare_bypass"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun cookieKey(provider: String) = "${provider}_cookie"

    private fun userAgentKey(provider: String) = "${provider}_ua"

    fun savedCookie(context: Context?, provider: String): String? =
        context?.let { prefs(it).getString(cookieKey(provider), null) }
            ?.takeIf { it.isNotBlank() }

    fun savedUserAgent(context: Context?, provider: String): String? =
        context?.let { prefs(it).getString(userAgentKey(provider), null) }
            ?.takeIf { it.isNotBlank() }

    fun clear(context: Context?, provider: String) {
        context?.let {
            prefs(it).edit().remove(cookieKey(provider)).remove(userAgentKey(provider)).apply()
        }
    }

    /** Headers com Cookie + User-Agent salvos (vazio se ainda não houver bypass). */
    fun headers(context: Context?, provider: String): Map<String, String> {
        val cookie = savedCookie(context, provider) ?: return emptyMap()
        val headers = mutableMapOf("Cookie" to cookie)
        savedUserAgent(context, provider)?.let { headers["User-Agent"] = it }
        return headers
    }

    /**
     * Tela de configuração: abre o site numa WebView com um botão "Salvar e fechar".
     * O cookie do site (ex.: RF_HUMAN, cf_clearance) e o User-Agent são guardados ao salvar.
     */
    fun showSettings(context: Context, provider: String, gateUrl: String) {
        val web = WebView(context)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        val userAgent = web.settings.userAgentString

        fun saveCurrent() {
            val cookie = CookieManager.getInstance().getCookie(gateUrl)
                ?.takeIf { it.isNotBlank() } ?: return
            prefs(context).edit()
                .putString(cookieKey(provider), cookie)
                .putString(userAgentKey(provider), userAgent)
                .apply()
            Log.i(TAG, "Bypass salvo ($provider)")
        }

        CookieManager.getInstance().setAcceptCookie(true)
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                // Mantém o cookie atualizado enquanto navega
                saveCurrent()
            }
        }

        val saveButton = Button(context).apply { text = "Salvar e fechar" }
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(saveButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val dialog = Dialog(context)
        saveButton.setOnClickListener {
            saveCurrent()
            dialog.dismiss()
        }
        dialog.setContentView(layout)
        dialog.setOnDismissListener { web.destroy() }
        web.loadUrl(gateUrl)
        dialog.show()
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (context.resources.displayMetrics.heightPixels * 0.85).toInt(),
        )
    }
}
