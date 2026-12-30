package com.blueocean.ai.assistant

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import com.blueocean.ai.MainActivity

/**
 * Lightweight translucent proxy for ACTION_ASSIST launches (e.g. Samsung One UI / fallback shortcuts).
 * Attempts to summon the floating VoiceInteractionSession if active, or opens MainActivity Voice Call cleanly.
 */
class AssistProxyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val summoned = BlueOceanVoiceInteractionService.requestAssistSession()
        if (!summoned) {
            val fallback = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(BlueOceanAssistantSession.EXTRA_LAUNCH_VOICE_CALL, true)
            }
            startActivity(fallback)
        }
        finish()
    }
}
