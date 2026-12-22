package com.playnex

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class CineOtakuPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(CineOtakuProvider())
    }
}
