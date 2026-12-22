package com.playnex.redeflix

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.playnex.CloudflareBypass

private const val PROVIDER_ID = "redeflix"
private const val GATE_URL = "https://redeflixapi.my/filme/141158"

@CloudstreamPlugin
class RedeFlixPlugin : Plugin() {
    override fun load(context: Context) {
        ProviderContext.context = context.applicationContext
        registerMainAPI(RedeFlixProvider())
        openSettings = { ctx -> CloudflareBypass.showSettings(ctx, PROVIDER_ID, GATE_URL) }
    }
}

/**
 * Contexto do app guardado no load do plugin.
 *
 * O `getContext()` de `com.lagradost.api` não existe no runtime do app instalado
 * (NoClassDefFoundError: ContextHelper_jvmKt), então o contexto vem do Plugin.
 */
object ProviderContext {
    var context: Context? = null
}
