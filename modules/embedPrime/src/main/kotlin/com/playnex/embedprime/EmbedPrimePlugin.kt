package com.playnex.embedprime

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class EmbedPrimePlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(EmbedPrimeProvider())
    }
}
