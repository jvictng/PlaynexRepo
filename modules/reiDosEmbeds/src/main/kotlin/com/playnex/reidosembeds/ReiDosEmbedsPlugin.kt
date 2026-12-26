package com.playnex.reidosembeds

import android.app.AlertDialog
import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

private const val PREFS_NAME = "reiDosEmbeds_prefs"
private const val KEY_SELECTED_DOMAIN = "selected_domain"

@CloudstreamPlugin
class ReiDosEmbedsPlugin : Plugin() {
    override fun load(context: Context) {
        ProviderContext.context = context.applicationContext
        registerMainAPI(ReiDosEmbedsProvider())
        openSettings = { ctx ->
            val dialog = AlertDialog.Builder(ctx)
            dialog.setTitle("Escolha o domínio espelho")
            dialog.setItems(EMBED_DOMAINS.toTypedArray()) { _, which ->
                val selected = EMBED_DOMAINS[which]
                DomainPrefs.saveSelectedDomain(selected)
            }
            dialog.setPositiveButton("OK") { _, _ -> }
            dialog.show()
        }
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

object DomainPrefs {
    private val prefs by lazy {
        ProviderContext.context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    val selectedDomain: String
        get() = prefs?.getString(KEY_SELECTED_DOMAIN, "v1.rdembed.online") ?: "v1.rdembed.online"

    fun saveSelectedDomain(domain: String) {
        prefs?.edit()?.putString(KEY_SELECTED_DOMAIN, domain)?.apply()
    }
}

val EMBED_DOMAINS = listOf(
    "v1.rdembed.online",
    "rdembed.online",
    "w1.rdembed.online",
    "v2.rdembed.lat",
    "v1.rdembed.lat",
)
