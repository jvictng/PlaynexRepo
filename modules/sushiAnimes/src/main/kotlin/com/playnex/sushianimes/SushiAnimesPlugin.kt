package com.playnex.sushianimes

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class SushiAnimesPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(SushiAnimesProvider())
    }
}
