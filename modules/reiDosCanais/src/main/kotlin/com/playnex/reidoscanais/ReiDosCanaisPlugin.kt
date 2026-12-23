package com.playnex.reidoscanais

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class ReiDosCanaisPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(ReiDosCanaisProvider())
    }
}
