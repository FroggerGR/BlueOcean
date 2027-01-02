package com.blueocean.ai

import android.app.Application
import com.blueocean.ai.agent.OvernightConsolidationWorker
import com.blueocean.ai.engine.NativeLlamaBridge

class BlueOceanApp : Application() {
    override fun onCreate() {
        super.onCreate()
        runCatching { NativeLlamaBridge.configureDspLibraryPath(applicationInfo.nativeLibraryDir) }
        runCatching { OvernightConsolidationWorker.scheduleNightly(this) }
    }
}
