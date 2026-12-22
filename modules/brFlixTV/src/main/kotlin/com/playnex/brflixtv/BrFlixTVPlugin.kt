package com.playnex.brflixtv

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class BrFlixTVPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(BrFlixTVProvider())
    }
}
