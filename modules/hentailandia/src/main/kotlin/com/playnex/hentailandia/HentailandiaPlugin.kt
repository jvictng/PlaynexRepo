package com.playnex.hentailandia

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class HentailandiaPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(HentailandiaProvider())
    }
}
