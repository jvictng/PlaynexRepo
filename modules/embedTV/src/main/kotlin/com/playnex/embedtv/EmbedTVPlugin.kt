package com.playnex.embedtv

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class EmbedTVPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(EmbedTVProvider())
    }
}
