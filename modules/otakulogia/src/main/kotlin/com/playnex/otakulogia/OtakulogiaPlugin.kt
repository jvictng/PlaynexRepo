package com.playnex.otakulogia

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class OtakulogiaPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(OtakulogiaProvider())
    }
}
