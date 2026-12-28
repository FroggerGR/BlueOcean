package com.blueocean.ai

import com.blueocean.ai.agent.NeonAgentOrchestrator
import com.blueocean.ai.agent.ProjectSteeringIntent
import com.blueocean.ai.engine.ModelCatalog
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.VoiceResponseSanitizer
import com.blueocean.ai.hardware.SnapdragonProfileDetector
import com.blueocean.ai.update.GitHubAutoUpdater
import com.blueocean.ai.voice.BargeInConfig
import com.blueocean.ai.voice.BargeInVadDetector
import com.blueocean.ai.voice.FemaleVoicePresets
import com.blueocean.ai.voice.FemaleVoiceSelector
import com.blueocean.ai.voice.KokoroModelInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automated End-to-End Voice Call, Human-Cadence, Snapdragon & Auto-Updater Test Suite (v2.0.0).
 * 10 scenarios verifying:
 * 1. Multi-turn voice conversation quality + zero markdown/URL/citation/stage-direction leak
 * 2. Adversarial thinking/monologue/token leak filter
 * 3. Voice steering vs normal conversational questions while a background project is running
 * 4. 100% On-Device Kokoro-82M female-only voice presets (Ava, Emma, Jenny, Aria) + offline fallback
 * 5. Hands-free barge-in VAD simulation
 * 6. Full automatic startup provisioning for S24 Ultra (12 GB), 8 GB, and 16 GB tiers
 * 7. Voice recovery prompt preserving VOICE CALL directive
 * 8. Human-like Anthropic/OpenAI/xAI prompting (zero em-dashes, anti-slop, few-shot, tightened sampling)
 * 9. Abliterated + Opus-distilled 4B flagship + 3B ultra-fast voice core + SD 8 Gen 3 KV sizing
 * 10. Private GitHub Launch Auto-Updater semver comparison & release JSON parsing
 */
class VoiceCallSimulationTestSuite {

    @Test
    fun scenario1_voiceCallSpokenOutputIsNaturalAndCleanOfMarkdownOrUrls() {
        val simulatedModelStream = listOf(
            "<th",
            "ink>The user wants to know what's happening with Artemis.",
            " Let me synthesize the live sources concisely.</think>",
            "*smiles* **NASA's Artemis mission** just cleared its wet dress rehearsal [1][2]. ",
            "Check https://nasa.gov/artemis for details. ",
            "They're targeting a launch window next month, which is huge for lunar exploration!"
        )

        val rawAcc = StringBuilder()
        var lastVisible = ""
        for (chunk in simulatedModelStream) {
            rawAcc.append(chunk)
            val vis = ResponseCleaner.cleanForStreaming(rawAcc.toString(), thinkingPreOpened = false)
            assertFalse("Leaked partial tag: $vis", vis.contains("<th", ignoreCase = true))
            assertFalse("Leaked thinking: $vis", vis.contains("wet dress") && rawAcc.indexOf("</think>") < 0)
            lastVisible = vis
        }

        val finalSpoken = VoiceResponseSanitizer.sanitizeForSpeech(lastVisible)
        assertTrue(finalSpoken.contains("NASA's Artemis mission just cleared its wet dress rehearsal."))
        assertTrue(finalSpoken.contains("targeting a launch window next month"))
        assertFalse("Markdown leaked to TTS", finalSpoken.contains("**"))
        assertFalse("Stage direction leaked to TTS", finalSpoken.contains("smiles"))
        assertFalse("Citation bracket leaked to TTS", finalSpoken.contains("[1]"))
        assertFalse("URL leaked to TTS", finalSpoken.contains("https://"))
    }

    @Test
    fun scenario2_adversarialThinkingAndMeaninglessOutputFilterBlocksAllLeaks() {
        val unclosed = "<think>Thinking Process: The user asked about weather. I should check sources..."
        assertEquals("", ResponseCleaner.cleanForFinal(unclosed, thinkingPreOpened = false))
        assertEquals("", ResponseCleaner.cleanForFinal(unclosed, thinkingPreOpened = true))

        val untaggedWithPivot = """
            Thinking Process:
            The user is asking for a quick coffee tip.
            I need to keep it warm and concise.
            Final Answer: Grind your beans right before brewing, it makes the biggest difference in flavor.
        """.trimIndent()
        assertEquals(
            "Grind your beans right before brewing, it makes the biggest difference in flavor.",
            ResponseCleaner.cleanForFinal(untaggedWithPivot)
        )

        val pureMonologue = """
            Okay, let's see.
            The user is asking me a question.
            I should respond warmly and avoid markdown.
            - keep it short
            - use contractions
        """.trimIndent()
        assertEquals("", ResponseCleaner.cleanForFinal(pureMonologue))

        val leaky = "<think>Need facts [SEARCH: current gold price]</think>Gold is trading near record highs.<|im_end|><|endoftext|>"
        assertEquals("Gold is trading near record highs.", ResponseCleaner.cleanForFinal(leaky))
        assertEquals("current gold price", ResponseCleaner.extractSearchTrigger(leaky))

        assertTrue(ResponseCleaner.isMeaninglessOutput("..."))
        assertTrue(ResponseCleaner.isMeaninglessOutput("  <|im_end|> "))
        assertFalse(ResponseCleaner.isMeaninglessOutput("Sure thing, I'm on it!"))
    }

    @Test
    fun scenario3_backgroundProjectVoiceSteeringDoesNotHijackNormalQuestions() {
        assertEquals(
            ProjectSteeringIntent.Status,
            NeonAgentOrchestrator.parseSteeringIntent("How's the project going?", hasActiveProject = true)
        )
        assertEquals(
            ProjectSteeringIntent.Pause,
            NeonAgentOrchestrator.parseSteeringIntent("Pause the project", hasActiveProject = true)
        )
        assertEquals(
            ProjectSteeringIntent.Resume,
            NeonAgentOrchestrator.parseSteeringIntent("Resume the build", hasActiveProject = true)
        )
        assertEquals(
            ProjectSteeringIntent.ShowPreview,
            NeonAgentOrchestrator.parseSteeringIntent("Pull up what you're working on", hasActiveProject = true)
        )
        val editIntent = NeonAgentOrchestrator.parseSteeringIntent(
            "Change the header color to deep sapphire",
            hasActiveProject = true
        )
        assertTrue(editIntent is ProjectSteeringIntent.Edit)

        assertNull(NeonAgentOrchestrator.parseSteeringIntent("Give me a weather update for Mobile", hasActiveProject = true))
        assertNull(NeonAgentOrchestrator.parseSteeringIntent("Make me laugh with a quick joke", hasActiveProject = true))
        assertNull(NeonAgentOrchestrator.parseSteeringIntent("Pull up live photos of the rocket launch", hasActiveProject = true))
        assertNull(NeonAgentOrchestrator.parseSteeringIntent("What is the latest news on SpaceX?", hasActiveProject = true))
        assertTrue(NeonAgentOrchestrator.isPhotoLookupIntent("Pull up live photos of the rocket launch"))
    }

    @Test
    fun scenario4_fourFemaleOnlyOnDeviceKokoroVoicePresetsAndOfflineFallback() {
        val presets = FemaleVoicePresets.all
        assertEquals(4, presets.size)
        assertEquals(listOf("ava", "emma", "jenny", "aria"), presets.map { it.id })

        // Distinct Kokoro-82M US-English female speaker IDs (af_heart=3, af_bella=2, af_nova=7, af_sky=10)
        assertEquals(listOf(3, 2, 7, 10), presets.map { it.kokoroSpeakerId })
        assertEquals(4, presets.map { it.kokoroVoiceCode }.distinct().size)
        for (preset in presets) {
            assertTrue("Expected af_* female speaker code for ${preset.id}", preset.kokoroVoiceCode.startsWith("af_"))
            assertTrue(preset.previewSample.isNotBlank())
        }

        // Verify KokoroModelInstaller has all 4 uncompressed Hugging Face assets
        val assetNames = KokoroModelInstaller.requiredAssets.map { it.fileName }
        assertTrue(assetNames.containsAll(listOf("model.int8.onnx", "voices.bin", "lexicon-us-en.txt", "tokens.txt")))
        assertTrue(KokoroModelInstaller.TOTAL_EXPECTED_BYTES > 140_000_000L)

        // Verify offline Google TTS fallback picks each preset's distinct local female voice & rejects network/male
        val pool = listOf(
            FemaleVoiceSelector.VoiceCandidate("en-us-x-iom-local", "en", "US", false, true), // male
            FemaleVoiceSelector.VoiceCandidate("en-us-x-tpf-network", "en", "US", true, true), // network (must be rejected)
            FemaleVoiceSelector.VoiceCandidate("en-us-x-tpf-local", "en", "US", false, true),
            FemaleVoiceSelector.VoiceCandidate("en-us-x-iob-local", "en", "US", false, true),
            FemaleVoiceSelector.VoiceCandidate("en-us-x-tpc-local", "en", "US", false, true),
            FemaleVoiceSelector.VoiceCandidate("en-us-x-iog-local", "en", "US", false, true)
        )
        val pickedOffline = presets.map { preset ->
            FemaleVoiceSelector.pickBestFemaleVoiceName(
                candidates = pool,
                preferNetworkHd = false,
                presetLocalKeys = preset.googleLocalVoiceKeys
            )
        }
        assertEquals(listOf("en-us-x-tpf-local", "en-us-x-iob-local", "en-us-x-tpc-local", "en-us-x-iog-local"), pickedOffline)
    }

    @Test
    fun scenario5_handsFreeBargeInVadRejectsStartupEchoAndCoughsButTriggersOnSpeech() {
        val vad = BargeInVadDetector()
        for (frame in 0 until 17) {
            assertFalse(vad.processFrame(rms = 0.25f, elapsedSinceStartMs = frame * 20L))
        }
        for (frame in 0 until 5) {
            assertFalse(vad.processFrame(rms = 0.18f, elapsedSinceStartMs = 400L + frame * 20L))
        }
        for (frame in 0 until 4) {
            assertFalse(vad.processFrame(rms = 0.01f, elapsedSinceStartMs = 520L + frame * 20L))
        }
        var triggered = false
        for (frame in 0 until BargeInConfig.MIN_SPEECH_FRAMES) {
            if (vad.processFrame(rms = 0.16f, elapsedSinceStartMs = 640L + frame * 20L)) {
                triggered = true
            }
        }
        assertTrue("Sustained speech must trigger hands-free barge-in", triggered)
    }

    @Test
    fun scenario6_startupAutoProvisioningCoversAllRequiredModelsPerDeviceTier() {
        val s24Ultra = SnapdragonProfileDetector.buildProfile("SM8650", 12L * 1024 * 1024 * 1024)
        assertEquals(ModelCatalog.FLAGSHIP_4B_MODEL_ID, s24Ultra.recommendedPrimaryModelId)
        val s24Models = ModelCatalog.requiredStartupModels(s24Ultra).map { it.id }
        assertEquals(
            listOf(
                ModelCatalog.BUNDLED_MODEL_ID,
                ModelCatalog.FLAGSHIP_4B_MODEL_ID,
                ModelCatalog.SWARM_ROUTER_MODEL_ID
            ),
            s24Models
        )

        val mid8Gb = SnapdragonProfileDetector.buildProfile("SM8650", 8L * 1024 * 1024 * 1024)
        assertEquals(ModelCatalog.BUNDLED_MODEL_ID, mid8Gb.recommendedPrimaryModelId)
        assertNotNull(ModelCatalog.allModels.firstOrNull { it.id == mid8Gb.recommendedPrimaryModelId })
        val midModels = ModelCatalog.requiredStartupModels(mid8Gb).map { it.id }
        assertEquals(listOf(ModelCatalog.BUNDLED_MODEL_ID, ModelCatalog.SWARM_ROUTER_MODEL_ID), midModels)

        val elite16Gb = SnapdragonProfileDetector.buildProfile("SM8750", 16L * 1024 * 1024 * 1024)
        assertEquals(ModelCatalog.FLAGSHIP_9B_MODEL_ID, elite16Gb.recommendedPrimaryModelId)
        val eliteModels = ModelCatalog.requiredStartupModels(elite16Gb).map { it.id }
        assertEquals(
            listOf(
                ModelCatalog.BUNDLED_MODEL_ID,
                ModelCatalog.FLAGSHIP_9B_MODEL_ID,
                ModelCatalog.SWARM_ROUTER_MODEL_ID
            ),
            eliteModels
        )
    }

    @Test
    fun scenario7_voiceRecoveryPromptPreservesVoiceModeDirective() {
        val voiceRecovery = PromptBuilder.buildThinkingToAnswerPrompt(
            userQuery = "What's the latest on the launch?",
            thinkingNotes = "The launch is scheduled for Friday morning at 8 AM Eastern.",
            isVoiceCall = true
        )
        assertTrue(voiceRecovery.contains("Active Mode: VOICE CALL"))
        assertTrue(voiceRecovery.contains("Output zero markdown"))
        assertTrue(voiceRecovery.endsWith("\n</think>\n"))

        val chatPrompt = PromptBuilder.buildChatPrompt(
            userQuery = "Hey, what's up?",
            thinkingLevel = ThinkingLevel.LOW,
            sessionMode = SessionMode.CHAT,
            isVoiceCall = true
        )
        assertTrue(chatPrompt.contains("Active Mode: VOICE CALL"))
        assertTrue(chatPrompt.endsWith("<think>\n</think>\n"))
    }

    @Test
    fun scenario8_humanConversationalPromptHasZeroEmDashesAntiSlopFewShotAndTightSampling() {
        // Zero em-dashes in system prompt so 4B models do not mirror them
        assertFalse("System prompt must not contain em-dash", PromptBuilder.STATIC_SYSTEM_PREFIX.contains("—"))
        assertTrue(PromptBuilder.STATIC_SYSTEM_PREFIX.startsWith("You are BlueOcean"))
        assertTrue(PromptBuilder.STATIC_SYSTEM_PREFIX.contains("delve"))

        // Fresh voice thread seeds natural few-shot human calibration
        val freshVoice = PromptBuilder.buildChatPrompt("Hey how's it going?", ThinkingLevel.LOW, isVoiceCall = true)
        assertTrue(freshVoice.contains("Yeah, I'm right here. What's going on?"))

        // Tighter local sampling eliminates tail-token AI-slop
        for (level in ThinkingLevel.entries) {
            assertTrue("topP too loose for ${level.label}", level.topP <= 0.88f)
            assertTrue("topK too loose for ${level.label}", level.topK <= 36)
        }
    }

    @Test
    fun scenario9_abliteratedDistilledFlagshipAndSnapdragon8Gen3BandwidthTuning() {
        val flagship = ModelCatalog.byId(ModelCatalog.FLAGSHIP_4B_MODEL_ID)
        assertTrue(flagship.fileName.contains("abliterated", ignoreCase = true))
        assertTrue(flagship.fileName.contains("Opus", ignoreCase = true))
        assertTrue(flagship.sizeMb in 1800..2300) // ~2.15 GB Q3_K_M hits 21-25 tok/s on SD 8 Gen 3

        val fastVoice = ModelCatalog.byId(ModelCatalog.FAST_3B_VOICE_MODEL_ID)
        assertTrue(fastVoice.fileName.contains("abliterated", ignoreCase = true))
        assertTrue(fastVoice.sizeMb < 2000)

        val s24 = SnapdragonProfileDetector.buildProfile("SM8650", 12L * 1024 * 1024 * 1024)
        assertEquals(4096, s24.recommendedContextTokens)
        assertEquals(8192, s24.longFormContextTokens)
        assertEquals(6, s24.generation.optimalDecodeThreads)
    }

    @Test
    fun scenario10_privateGitHubAutoUpdaterSemverAndReleaseJsonParsing() {
        assertTrue(GitHubAutoUpdater.isNewerVersion("v2.0.1", "2.0.0-internal"))
        assertTrue(GitHubAutoUpdater.isNewerVersion("2.1.0", "2.0.0-internal"))
        assertFalse(GitHubAutoUpdater.isNewerVersion("v2.0.0", "2.0.0-internal"))
        assertFalse(GitHubAutoUpdater.isNewerVersion("v1.7.0", "2.0.0-internal"))

        val releaseJson = """
            {
              "tag_name": "v2.0.1",
              "name": "BlueOcean v2.0.1",
              "draft": false,
              "assets": [
                {
                  "name": "BlueOcean-v2.0.1-arm64.apk",
                  "url": "https://api.github.com/repos/owner/blueocean/releases/assets/101",
                  "size": 38500000
                },
                {
                  "name": "BlueOcean-v2.0.1-arm64.apk.sha256",
                  "url": "https://api.github.com/repos/owner/blueocean/releases/assets/102",
                  "size": 95
                }
              ]
            }
        """.trimIndent()
        val parsed = GitHubAutoUpdater.parseLatestReleaseJson(releaseJson)
        assertNotNull(parsed)
        assertEquals("v2.0.1", parsed!!.tagName)
        assertEquals("https://api.github.com/repos/owner/blueocean/releases/assets/101", parsed.apkAssetUrl)
        assertEquals("https://api.github.com/repos/owner/blueocean/releases/assets/102", parsed.sha256AssetUrl)

        val draftJson = """{"tag_name":"v2.0.2","draft":true,"assets":[]}"""
        assertNull(GitHubAutoUpdater.parseLatestReleaseJson(draftJson))
    }
}
