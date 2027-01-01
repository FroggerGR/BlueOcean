package com.blueocean.ai

import android.app.Application
import com.blueocean.ai.agent.OvernightConsolidationWorker

class BlueOceanApp : Application() {
    override fun onCreate() {
        super.onCreate()
        runCatching { OvernightConsolidationWorker.scheduleNightly(this) }
    }
}
