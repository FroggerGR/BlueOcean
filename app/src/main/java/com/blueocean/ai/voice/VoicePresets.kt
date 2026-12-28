package com.blueocean.ai.voice

/**
 * Curated female-only natural voice presets for BlueOcean Live Voice Call (100% On-Device).
 * - Tier 1 (Primary): Kokoro-82M v1.0 neural female speaker IDs via Sherpa-ONNX (zero online calls)
 * - Tier 2 (Temporary fallback while Kokoro downloads): Offline local Google TTS female voices
 */
data class FemaleVoicePreset(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val kokoroSpeakerId: Int,
    val kokoroVoiceCode: String,
    val kokoroSpeed: Float,
    val googleLocalVoiceKeys: List<String>,
    val googleSpeechRate: Float,
    val googlePitch: Float,
    val previewSample: String
)

object FemaleVoicePresets {
    const val PREFS_NAME = "blueocean_voice_prefs"
    const val KEY_PRESET_ID = "selected_voice_preset_id"
    const val DEFAULT_PRESET_ID = "ava"

    val all: List<FemaleVoicePreset> = listOf(
        FemaleVoicePreset(
            id = "ava",
            displayName = "Ava",
            subtitle = "Warm & expressive",
            kokoroSpeakerId = 3,
            kokoroVoiceCode = "af_heart",
            kokoroSpeed = 1.02f,
            googleLocalVoiceKeys = listOf("en-us-x-tpf-local"),
            googleSpeechRate = 1.02f,
            googlePitch = 1.00f,
            previewSample = "Hi, I'm Ava. Everything runs right here on your phone, so just jump in whenever you want to talk."
        ),
        FemaleVoicePreset(
            id = "emma",
            displayName = "Emma",
            subtitle = "Calm & gentle",
            kokoroSpeakerId = 2,
            kokoroVoiceCode = "af_bella",
            kokoroSpeed = 0.97f,
            googleLocalVoiceKeys = listOf("en-us-x-iob-local"),
            googleSpeechRate = 0.96f,
            googlePitch = 0.97f,
            previewSample = "Hi, I'm Emma. I'll keep things calm, natural, and easy to follow."
        ),
        FemaleVoicePreset(
            id = "jenny",
            displayName = "Jenny",
            subtitle = "Bright & friendly",
            kokoroSpeakerId = 7,
            kokoroVoiceCode = "af_nova",
            kokoroSpeed = 1.04f,
            googleLocalVoiceKeys = listOf("en-us-x-tpc-local"),
            googleSpeechRate = 1.05f,
            googlePitch = 1.03f,
            previewSample = "Hey there, I'm Jenny! Ready to brainstorm or talk through whatever's on your mind."
        ),
        FemaleVoicePreset(
            id = "aria",
            displayName = "Aria",
            subtitle = "Crisp & assured",
            kokoroSpeakerId = 10,
            kokoroVoiceCode = "af_sky",
            kokoroSpeed = 1.00f,
            googleLocalVoiceKeys = listOf("en-us-x-iog-local", "en-us-x-sfg-local"),
            googleSpeechRate = 1.00f,
            googlePitch = 0.98f,
            previewSample = "Hello, I'm Aria. Let's get straight to what matters."
        )
    )

    fun byId(id: String?): FemaleVoicePreset =
        all.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: all.first()
}
