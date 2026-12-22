package com.playnex.animesonline

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class AnimesOnlinePlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(AnimesOnlineProvider())
    }
}
