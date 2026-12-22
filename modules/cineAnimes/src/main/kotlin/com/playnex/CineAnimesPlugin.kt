package com.playnex

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class CineAnimesPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(CineAnimesProvider())
    }
}
