package com.blueocean.ai

import com.blueocean.ai.agent.NeonAgentOrchestrator
import com.blueocean.ai.agent.NeonCommand
import com.blueocean.ai.agent.ProjectSteeringIntent
import com.blueocean.ai.assistant.ScreenAction
import com.blueocean.ai.assistant.ScreenInteractionBridge
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.data.HybridRagEngine
import com.blueocean.ai.engine.ContextWindowManager
import com.blueocean.ai.engine.FileArtifactEngine
import com.blueocean.ai.engine.ModelCatalog
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ThreadTurn
import com.blueocean.ai.hardware.SnapdragonGen
import com.blueocean.ai.hardware.SnapdragonProfileDetector
import com.blueocean.ai.search.CitationVerifier
import com.blueocean.ai.search.HtmlContentExtractor
import com.blueocean.ai.search.SearchDecision
import com.blueocean.ai.search.WebSearchEngine
import com.blueocean.ai.search.WebSource
import com.blueocean.ai.ui.BlueOceanViewModel
import com.blueocean.ai.voice.BargeInVadDetector
import com.blueocean.ai.voice.FemaleVoiceSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlueOceanCoreTestSuite {

    @Test
    fun snapdragonFlagshipsSinceS24UltraMapToExactHtpVersions() {
        val gb12 = 12L * 1024L * 1024L * 1024L
        val gb16 = 16L * 1024L * 1024L * 1024L

        val s24 = SnapdragonProfileDetector.buildProfile("SM8650", gb12)
        assertEquals(SnapdragonGen.SD_8_GEN_3, s24.generation)
        assertEquals("v75", s24.generation.htpArch)
        assertEquals(ModelCatalog.BUNDLED_MODEL_ID, s24.recommendedPrimaryModelId)

        val s25 = SnapdragonProfileDetector.buildProfile("SM8750", gb12)
        assertEquals(SnapdragonGen.SD_8_ELITE, s25.generation)
        assertEquals("v79", s25.generation.htpArch)

        val s26 = SnapdragonProfileDetector.buildProfile("SM8850", gb16)
        assertEquals(SnapdragonGen.SD_8_ELITE_GEN_5, s26.generation)
        assertEquals("v81", s26.generation.htpArch)
        assertTrue(s26.generation.hasBaseSmeOnlyGuard)
        assertTrue(s26.is16GbTier)
        assertEquals("qwen3.5-9b-q4_0", s26.recommendedPrimaryModelId)

        val gen6 = SnapdragonProfileDetector.buildProfile("SM8950", gb16)
        assertEquals(SnapdragonGen.SD_8_ELITE_GEN_6, gen6.generation)
        assertEquals("v85", gen6.generation.htpArch)

        val gen6Extreme = SnapdragonProfileDetector.buildProfile("SM8975", gb16)
        assertEquals(SnapdragonGen.SD_8_ELITE_EXTREME_GEN_6, gen6Extreme.generation)
        assertEquals(113.8, gen6Extreme.generation.peakBandwidthGbs, 0.01)
    }

    @Test
    fun citationVerifierStripsPhantomCitationsAndKeepsValid() {
        val sources = listOf(
            WebSource(1, "NOAA", "https://noaa.gov/vents", "noaa.gov", "Chemosynthesis", "Chemosynthesis", "SearXNG"),
            WebSource(2, "Nature", "https://nature.com/deep", "nature.com", "Extremophiles", "Extremophiles", "SearXNG")
        )
        val raw = "Vents fuel chemosynthesis [1] and extremophiles [2], not sunlight [9] or magic [42]."
        val verified = CitationVerifier.verify(raw, sources)
        assertEquals(listOf(1, 2), verified.citedIndices)
        assertEquals(2, verified.strippedPhantomCount)
        assertFalse(verified.sanitizedText.contains("[9]"))
        assertFalse(verified.sanitizedText.contains("[42]"))
        assertTrue(verified.sanitizedText.contains("[1]"))
        assertTrue(verified.sanitizedText.contains("[2]"))
    }

    @Test
    fun hybridRagEngineRanksExactMatchFirstAndBoostsNewsOnTimeSensitiveQueries() {
        val sources = listOf(
            WebSource(1, "Weather", "https://a.example", "a.example", "Sunny afternoon", "Sunny afternoon in Florida", "DDG"),
            WebSource(2, "Qualcomm NPU", "https://b.example", "b.example", "Hexagon HTP v81", "Snapdragon 8 Elite Gen 5 features Hexagon HTP v81 with INT2 and FP8 quantization.", "DDG")
        )
        val ranked = HybridRagEngine.rankPassages("Hexagon HTP v81 INT2 quantization", sources, topK = 2)
        assertEquals(1, ranked.size)
        assertEquals(2, ranked.first().sourceIndex)

        val cubaSources = listOf(
            WebSource(1, "Cuba - Wikipedia", "https://en.wikipedia.org/wiki/Cuba", "en.wikipedia.org", "Cuba is an island country in the Caribbean.", "Cuba is an island country in the Caribbean.", "Wikipedia"),
            WebSource(2, "BBC News: Cuba latest", "https://bbc.com/news/cuba", "bbc.com", "US officials comment on Cuba tensions today.", "US officials comment on Cuba tensions today.", "Google News")
        )
        val cubaRanked = HybridRagEngine.rankPassages("whats going on in cuba right now?", cubaSources, topK = 2, isTimeSensitive = true)
        assertEquals(2, cubaRanked.first().sourceIndex)
    }

    @Test
    fun duckDuckGoLiteRejectsSilentHttp202RateLimit() {
        val engine = WebSearchEngine()
        val sampleHtml = """
            <a class="result-link" href="https://example.org/ai">Local AI</a>
            <td class="result-snippet">Fast on-device models</td>
        """.trimIndent()

        assertTrue(engine.parseDuckDuckGoLiteHtml(202, sampleHtml, 5).isEmpty())

        val ok = engine.parseDuckDuckGoLiteHtml(200, sampleHtml, 5)
        assertEquals(1, ok.size)
        assertEquals("https://example.org/ai", ok[0].url)
        assertEquals("example.org", ok[0].domain)
    }

    @Test
    fun searxngParserEnforcesHttpsOnlyForRethinkDnsSafety() {
        val engine = WebSearchEngine()
        val json = """
            {"results":[
              {"title":"Insecure","url":"http://insecure.example/a","content":"skip me"},
              {"title":"Secure","url":"https://secure.example/b","content":"keep me"}
            ]}
        """.trimIndent()
        val parsed = engine.parseSearxngJson(json, 5)
        assertEquals(1, parsed.size)
        assertEquals("https://secure.example/b", parsed[0].url)
    }

    @Test
    fun htmlExtractorStripsScriptsAndStyles() {
        val html = "<html><head><title>BlueOcean &amp; AI</title><style>body{color:red}</style></head>" +
            "<body><script>alert(1)</script><p>Clean pelagic text.</p></body></html>"
        val extracted = HtmlContentExtractor.extract("https://blueocean.local/doc", html)
        assertEquals("BlueOcean & AI", extracted.title)
        assertTrue(extracted.cleanText.contains("Clean pelagic text."))
        assertFalse(extracted.cleanText.contains("alert"))
    }

    @Test
    fun neonAgentCommandsAndSafeMathWorkDeterministically() {
        assertTrue(NeonAgentOrchestrator.parseCommand("/swarm audit chips") is NeonCommand.Swarm)
        assertTrue(NeonAgentOrchestrator.parseCommand("/plan build apk") is NeonCommand.Plan)
        assertTrue(NeonAgentOrchestrator.parseCommand("/learn always concise") is NeonCommand.Learn)
        assertTrue(NeonAgentOrchestrator.parseCommand("/schedule check news") is NeonCommand.Schedule)

        val plan = NeonAgentOrchestrator.buildPlanSteps("Deploy BlueOcean")
        assertEquals(AgentTaskStatus.NEEDS_APPROVAL, plan.first().initialStatus)

        val math = NeonAgentOrchestrator.evaluateSafeMath("(12.5 * 4) + 10 / 2")
        assertEquals(55.0, math.getOrThrow(), 0.0001)
        assertTrue(NeonAgentOrchestrator.evaluateSafeMath("rm -rf /").isFailure)
    }

    @Test
    fun promptBuilderEnforcesBlueOceanIdentityAbliteratedDefaultAndRecencyWeighting() {
        val defaultModel = ModelCatalog.byId(ModelCatalog.BUNDLED_MODEL_ID)
        assertEquals("lfm3-1.7b-q4_k_m", defaultModel.id)
        assertTrue(defaultModel.fileName.contains("LFM3-1.7B", ignoreCase = true))
        assertTrue(defaultModel.downloadUrl.contains("LiquidAI/LFM3-1.7B-GGUF"))

        val history = listOf(
            ThreadTurn("first topic", "No output generated."),
            ThreadTurn("tell me about Cuba", "Here is the current diplomatic overview.")
        )
        val prompt = PromptBuilder.buildChatPrompt(
            userQuery = "continue",
            thinkingLevel = ThinkingLevel.MED,
            sessionMode = SessionMode.TASK,
            historyTurns = history
        )
        assertTrue(prompt.startsWith("<|im_start|>system\n${PromptBuilder.STATIC_SYSTEM_PREFIX}"))
        assertTrue(prompt.contains("Your name is BlueOcean"))
        assertTrue(prompt.contains("Active Mode: TASK"))
        assertFalse(prompt.contains("No output generated."))
        assertTrue(prompt.contains("tell me about Cuba"))
        assertFalse(prompt.endsWith("<think>\n</think>\n"))
        val lowPrompt = PromptBuilder.buildChatPrompt("hi", ThinkingLevel.LOW)
        assertTrue(lowPrompt.endsWith("<think>\n</think>\n"))
    }

    @Test
    fun responseCleanerHidesUnclosedThinkMonologueAndReturnsClosedAnswer() {
        val unclosed = "<think>The user asked about Cuba relations. Let me think carefully."
        val finalOut = ResponseCleaner.cleanForFinal(unclosed)
        assertEquals("", finalOut)

        val closed = "<think>internal thoughts</think>Hello! I am BlueOcean."
        assertEquals("Hello! I am BlueOcean.", ResponseCleaner.cleanForFinal(closed))
    }

    @Test
    fun fileArtifactEngineParsesExplicitTagsAndFencedCodeFallback() {
        val tagged = """
            Here is your script.
            <blueocean_file name="hello.py">
            print("hello blueocean")
            </blueocean_file>
        """.trimIndent()
        val (prose1, specs1) = FileArtifactEngine.parseSpecs(tagged, "make a python file", isTaskMode = true)
        assertEquals(1, specs1.size)
        assertEquals("hello.py", specs1[0].fileName)
        assertTrue(specs1[0].content.contains("print(\"hello blueocean\")"))
        assertFalse(prose1.contains("<blueocean_file"))

        val fenced = """
            Sure, here is the CSV:
            ```csv
            name,score
            BlueOcean,100
            ```
        """.trimIndent()
        val (_, specs2) = FileArtifactEngine.parseSpecs(fenced, "create a csv file with scores", isTaskMode = false)
        assertEquals(1, specs2.size)
        assertTrue(specs2[0].fileName.endsWith(".csv"))
        assertTrue(specs2[0].content.contains("BlueOcean,100"))
    }

    @Test
    fun hiddenThinkingStaysHiddenDuringStreamingUntilClosed() {
        val midThink = "<think>Checking recent Cuba news sources carefully"
        assertTrue(ResponseCleaner.isThinkingHidden(midThink))
        assertEquals("", ResponseCleaner.cleanForStreaming(midThink))

        val afterClose = "<think>Checked sources.</think>The US launched strikes on Cuba [1]."
        assertFalse(ResponseCleaner.isThinkingHidden(afterClose))
        assertEquals("The US launched strikes on Cuba [1].", ResponseCleaner.cleanForStreaming(afterClose))
    }

    @Test
    fun liveNewsRssParsersAndSmartSearchGateWorkCleanly() {
        // Smart search gate fixes "OK" / "who are you" / "ok." pollution from screen recording
        assertFalse(WebSearchEngine.shouldSearchWeb("ok."))
        assertFalse(WebSearchEngine.shouldSearchWeb("ok. who are you"))
        assertFalse(WebSearchEngine.shouldSearchWeb("continue"))
        assertTrue(WebSearchEngine.shouldSearchWeb("whats going on in cuba right now?"))
        assertTrue(WebSearchEngine.shouldSearchWeb("ok. write me an essay on Cuba and the US strikes."))
        assertTrue(WebSearchEngine.isTimeSensitiveQuery("whats going on in cuba right now?"))

        val kwEssay = WebSearchEngine.extractSearchKeywords("ok. write me an essay on Cuba and the US strikes.")
        assertFalse(kwEssay.lowercase().startsWith("ok"))
        assertFalse(kwEssay.lowercase().contains("essay"))
        assertTrue(kwEssay.contains("Cuba"))

        val kw = WebSearchEngine.extractSearchKeywords("ok search the web and tell me whats going on with Cuba conflict?")
        assertFalse(kw.lowercase().contains("search the web"))
        assertTrue(kw.contains("Cuba"))

        val engine = WebSearchEngine()
        val bingXml = """
            <rss><channel><item>
              <title>US strikes Cuba targets</title>
              <link>http://www.bing.com/news/apiclick.aspx?url=https%3a%2f%2fapnews.com%2farticle%2fcuba-123&amp;mkt=en-us</link>
              <description>Precision strikes launched Monday.</description>
              <pubDate>Mon, 28 Dec 2026 08:00:00 GMT</pubDate>
              <News:Source>AP News</News:Source>
            </item></channel></rss>
        """.trimIndent()
        val bingHits = engine.parseBingNewsRss(bingXml, 5)
        assertEquals(1, bingHits.size)
        assertEquals("https://apnews.com/article/cuba-123", bingHits[0].url)
        assertEquals("AP News", bingHits[0].domain)
        assertTrue(bingHits[0].snippet.contains("Precision strikes"))

        val gnewsXml = """
            <rss><channel><item>
              <title>Cuba Live Updates - Reuters</title>
              <link>https://news.google.com/rss/articles/CBMiTest</link>
              <pubDate>Mon, 28 Dec 2026 16:40:00 GMT</pubDate>
              <source url="https://www.reuters.com">Reuters</source>
            </item></channel></rss>
        """.trimIndent()
        val gHits = engine.parseGoogleNewsRss(gnewsXml, 5)
        assertEquals(1, gHits.size)
        assertEquals("Reuters", gHits[0].domain)
    }

    @Test
    fun repetitionGuardStopsExactRecordingLoopsAndAlternatingCycles() {
        val essayLoop = """
            1. I will write an essay on Cuba and the US strikes based on the provided sources.
            2. I will write an essay on Cuba and the US strikes based on the provided sources.
            3. I will write an essay on Cuba and the US strikes based on the provided sources.
        """.trimIndent()
        assertTrue(RepetitionGuard.checkStreaming(essayLoop).tripped)
        val cleanEssay = RepetitionGuard.sanitize(essayLoop)
        assertTrue(cleanEssay.lines().size == 1)

        val alternatingLoop = """
            3. The United States has imposed sanctions on Cuban officials over energy policy.
            4. The Cuban government has criticized Washington for economic pressure.
            5. The United States has imposed sanctions on Cuban officials over energy policy.
            6. The Cuban government has criticized Washington for economic pressure.
        """.trimIndent()
        assertTrue(RepetitionGuard.checkStreaming(alternatingLoop).tripped)
        val cleanAlt = RepetitionGuard.sanitize(alternatingLoop)
        assertEquals(2, cleanAlt.lines().size)
    }

    @Test
    fun screenInteractionActionParserRecognizesUserCommands() {
        val tap = ScreenInteractionBridge.parseRequestedAction("tap Send")
        assertTrue(tap is ScreenAction.ClickText)
        assertEquals("Send", (tap as ScreenAction.ClickText).label)

        val type = ScreenInteractionBridge.parseRequestedAction("type Hello BlueOcean")
        assertTrue(type is ScreenAction.TypeText)
        assertEquals("Hello BlueOcean", (type as ScreenAction.TypeText).text)

        assertEquals(ScreenAction.ScrollDown, ScreenInteractionBridge.parseRequestedAction("scroll down"))
        assertEquals(ScreenAction.GoBack, ScreenInteractionBridge.parseRequestedAction("go back"))
        assertEquals(ScreenAction.GoHome, ScreenInteractionBridge.parseRequestedAction("go home"))
    }

    @Test
    fun multiSourceParsersAndOnlinePhotoExtractionWorkCleanly() {
        val engine = WebSearchEngine()
        val bingWebXml = """
            <rss><channel><item>
              <title>911 GT3 - Porsche USA</title>
              <link>https://www.porsche.com/usa/models/911/911-gt3/</link>
              <description>Naturally aspirated flat-six sports car.</description>
            </item></channel></rss>
        """.trimIndent()
        val webHits = engine.parseBingWebRss(bingWebXml, 4)
        assertEquals(1, webHits.size)
        assertEquals("Bing Web", webHits[0].provider)
        assertEquals("https://www.porsche.com/usa/models/911/911-gt3/", webHits[0].url)

        val bingNewsWithImg = """
            <rss><channel><item>
              <title>Breaking Cuba Update</title>
              <link>http://www.bing.com/news/apiclick.aspx?url=https%3a%2f%2fyahoo.com%2fnews%2fcuba</link>
              <description>Latest diplomatic update.</description>
              <News:Source>Yahoo</News:Source>
              <News:Image>http://www.bing.com/th?id=ONUT.TestImg&amp;pid=News</News:Image>
            </item></channel></rss>
        """.trimIndent()
        val newsHits = engine.parseBingNewsRss(bingNewsWithImg, 4)
        assertEquals(1, newsHits.size)
        assertTrue(newsHits[0].imageUrl?.startsWith("https://www.bing.com/th?") == true)
        assertTrue(newsHits[0].imageUrl?.contains("&w=960&h=540&c=14") == true)

        val wikiJson = """
            {"query":{"pages":{"1":{"title":"Porsche 911","index":1,"extract":"Sports car by Porsche.","fullurl":"https://en.wikipedia.org/wiki/Porsche_911","thumbnail":{"source":"https://upload.wikimedia.org/911.jpg"}}}}}
        """.trimIndent()
        val wikiHits = engine.parseWikipediaGeneratorJson(wikiJson, 3)
        assertEquals(1, wikiHits.size)
        assertEquals("Wikipedia", wikiHits[0].provider)
        assertEquals("https://upload.wikimedia.org/911.jpg", wikiHits[0].imageUrl)

        val html = """<html><head><meta property="og:image" content="https://cdn.example.com/hero.jpg"></head><body>Hello</body></html>"""
        val extracted = HtmlContentExtractor.extract("https://example.com/post", html)
        assertEquals("https://cdn.example.com/hero.jpg", extracted.imageUrl)
    }

    @Test
    fun preOpenedThinkingNeverLeaksAndRelevanceContextIsolatesPriorTurns() {
        val midRaw = "Checking user request step by step..."
        assertTrue(ResponseCleaner.isThinkingHidden(midRaw, thinkingPreOpened = true))
        assertEquals("", ResponseCleaner.cleanForStreaming(midRaw, thinkingPreOpened = true))
        assertEquals("", ResponseCleaner.cleanForFinal(midRaw, thinkingPreOpened = true))
        assertTrue(ResponseCleaner.extractBackendThinking(midRaw, thinkingPreOpened = true).contains("step by step"))

        val doneRaw = "Private note only.</think>Here is your clean frontend answer."
        assertFalse(ResponseCleaner.isThinkingHidden(doneRaw, thinkingPreOpened = true))
        assertEquals("Here is your clean frontend answer.", ResponseCleaner.cleanForStreaming(doneRaw, thinkingPreOpened = true))
        assertEquals("Here is your clean frontend answer.", ResponseCleaner.cleanForFinal(doneRaw, thinkingPreOpened = true))

        val turns = listOf(
            ThreadTurn("Tell me about Porsche 911 GT3 specs", "Flat-six 4.0L engine with 502 hp."),
            ThreadTurn("What is the weather in Mobile?", "Sunny and 72F."),
            ThreadTurn("Write a Python hello world", "print('hello')")
        )
        val weighted = ContextWindowManager.buildWeightedHistory(turns, currentQuery = "How fast is the Porsche 911 GT3?")
        assertEquals(2, weighted.verbatimTurns.size)
        assertTrue(weighted.olderDigest.contains("Porsche 911 GT3"))
        assertTrue(weighted.olderDigest.contains("Already Answered"))

        val prompt = PromptBuilder.buildChatPrompt("How fast is the Porsche 911 GT3?", ThinkingLevel.MED, historyTurns = turns)
        assertTrue(prompt.endsWith("<think>\n"))
        assertTrue(prompt.contains("answer ONLY this message"))

        val g1 = NeonAgentOrchestrator.parseCommand("gauntlet loop 8 cycles build and audit a Python scraper")
        assertTrue(g1 is NeonCommand.Gauntlet)
        assertEquals(8, (g1 as NeonCommand.Gauntlet).maxCycles)

        val g2 = NeonAgentOrchestrator.parseCommand("/gauntlet audit my project overnight")
        assertTrue(g2 is NeonCommand.Gauntlet)
        assertEquals(6, (g2 as NeonCommand.Gauntlet).maxCycles)
    }

    // ── v1.5.0 QC Tests ──────────────────────────────────────────────────────────────────────

    @Test
    fun autonomousSearchClassifierSeparatesNeverAutoAndDeferCleanly() {
        // Pure coding, greetings, math, creative writing -> NEVER_SEARCH
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("hey"))
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("write a Python function to sort a list"))
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("what is 24 * 17?"))
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("write a short poem about the deep ocean"))

        // Time-sensitive, live prices, breaking news, explicit search -> AUTO_SEARCH
        assertEquals(SearchDecision.AUTO_SEARCH, WebSearchEngine.classifySearchNeed("whats going on in cuba right now?"))
        assertEquals(SearchDecision.AUTO_SEARCH, WebSearchEngine.classifySearchNeed("what is the current price of bitcoin today?"))
        assertEquals(SearchDecision.AUTO_SEARCH, WebSearchEngine.classifySearchNeed("weather in Mobile Alabama tomorrow"))
        assertEquals(SearchDecision.AUTO_SEARCH, WebSearchEngine.classifySearchNeed("search the web for Snapdragon 8 Elite Gen 5 specs"))

        // Evergreen knowledge / ambiguous queries -> DEFER_TO_THINKING so model decides inside <think>
        assertEquals(SearchDecision.DEFER_TO_THINKING, WebSearchEngine.classifySearchNeed("who invented the diesel engine?"))
        assertEquals(SearchDecision.DEFER_TO_THINKING, WebSearchEngine.classifySearchNeed("explain how neural network attention works"))
    }

    @Test
    fun midThinkingSearchTriggerExtractsQueryAndNeverLeaksToUser() {
        val preOpenedRaw = "I should verify the exact launch date.\n[SEARCH: Starship Flight 10 launch date]\n"
        assertEquals("Starship Flight 10 launch date", ResponseCleaner.extractSearchTrigger(preOpenedRaw, thinkingPreOpened = true))

        val explicitThink = "<think>Need live data. [SEARCH: Mobile AL weather]</think>It is sunny."
        assertEquals("Mobile AL weather", ResponseCleaner.extractSearchTrigger(explicitThink, thinkingPreOpened = false))

        // Strip any stray marker or partial streaming fragment from frontend display
        assertEquals("Here is your answer.", ResponseCleaner.stripSearchMarkers("[SEARCH: foo bar] Here is your answer."))
        assertEquals("Here is your answer.", ResponseCleaner.stripSearchMarkers("Here is your answer. [SEARCH: partial"))
        assertEquals("Clean answer.", ResponseCleaner.cleanForStreaming("<think>ok</think>[SEARCH: leak] Clean answer."))
    }

    @Test
    fun searchFailureFallbackNotifiesUserInChatAndVoiceWithoutDuplicating() {
        val chatNoCache = BlueOceanViewModel.appendSearchFailureNoticeIfNeeded(
            answer = "The capital of France is Paris.",
            searchFailed = true,
            hasOfflineCache = false,
            isVoiceCall = false
        )
        assertTrue(chatNoCache.contains("The capital of France is Paris."))
        assertTrue(chatNoCache.contains("Live web search isn't currently working"))

        val voiceWithCache = BlueOceanViewModel.appendSearchFailureNoticeIfNeeded(
            answer = "Cuba has faced energy grid outages.",
            searchFailed = true,
            hasOfflineCache = true,
            isVoiceCall = true
        )
        assertTrue(voiceWithCache.contains("live search is down"))
        assertTrue(voiceWithCache.contains("saved sources"))

        // If the model already mentioned live web search failure, do not append a duplicate notice
        val alreadyNoted = "Live web search isn't working right now, so from local knowledge: Paris."
        assertEquals(
            alreadyNoted,
            BlueOceanViewModel.appendSearchFailureNoticeIfNeeded(alreadyNoted, searchFailed = true, hasOfflineCache = false, isVoiceCall = false)
        )

        // When search did not fail, return verbatim
        assertEquals(
            "All good.",
            BlueOceanViewModel.appendSearchFailureNoticeIfNeeded("All good.", searchFailed = false, hasOfflineCache = false, isVoiceCall = false)
        )

        // PromptBuilder injects searchFailed guidance cleanly
        val failPrompt = PromptBuilder.buildChatPrompt("latest news", ThinkingLevel.MED, searchFailed = true)
        assertTrue(failPrompt.contains("Live web search is currently unavailable"))
    }

    @Test
    fun femaleVoiceSelectorPrioritizesLocalEnUsFemaleAndExcludesMaleVoices() {
        val candidates = listOf(
            FemaleVoiceSelector.VoiceCandidate("en-us-x-iom-local", "en", "US", isNetworkRequired = false, isInstalled = true),
            FemaleVoiceSelector.VoiceCandidate("en-us-x-tpd-local", "en", "US", isNetworkRequired = false, isInstalled = true),
            FemaleVoiceSelector.VoiceCandidate("en-us-x-tpf-network", "en", "US", isNetworkRequired = true, isInstalled = true),
            FemaleVoiceSelector.VoiceCandidate("en-us-x-iob-local", "en", "US", isNetworkRequired = false, isInstalled = true),
            FemaleVoiceSelector.VoiceCandidate("en-us-x-tpf-local", "en", "US", isNetworkRequired = false, isInstalled = false)
        )
        // Strictly offline: never picks network voices; tpf-local is uninstalled, so iob-local wins over male voices
        assertEquals("en-us-x-iob-local", FemaleVoiceSelector.pickBestFemaleVoiceName(candidates, preferNetworkHd = false))
        assertEquals("en-us-x-iob-local", FemaleVoiceSelector.pickBestFemaleVoiceName(candidates, preferNetworkHd = true))

        val onlyMale = listOf(
            FemaleVoiceSelector.VoiceCandidate("en-us-x-iom-local", "en", "US", isNetworkRequired = false, isInstalled = true),
            FemaleVoiceSelector.VoiceCandidate("en-us-x-iol-local", "en", "US", isNetworkRequired = false, isInstalled = true)
        )
        assertNull(FemaleVoiceSelector.pickBestFemaleVoiceName(onlyMale))
    }

    @Test
    fun bargeInVadDetectorRejectsBlankingAndCoughsAndConfirmsSustainedSpeech() {
        val vad = BargeInVadDetector(minRmsThreshold = 0.050f, minSpeechFrames = 10, maxFrameDrops = 2)

        // During startup blanking (< 450ms), loud TTS onset never triggers barge-in
        for (i in 0 until 15) {
            assertFalse(vad.processFrame(rms = 0.25f, elapsedSinceStartMs = i * 20L))
        }

        // Short cough / desk click (5 frames) after blanking does NOT trigger
        for (i in 0 until 5) {
            assertFalse(vad.processFrame(rms = 0.22f, elapsedSinceStartMs = 600L + i * 20L))
        }
        // Silence resets streak
        for (i in 0 until 4) {
            assertFalse(vad.processFrame(rms = 0.01f, elapsedSinceStartMs = 700L + i * 20L))
        }

        // Sustained user speech (11 speech frames with 1 brief syllable dip) triggers barge-in
        var triggered = false
        for (i in 0 until 12) {
            val rms = if (i == 5) 0.015f else 0.20f
            if (vad.processFrame(rms = rms, elapsedSinceStartMs = 900L + i * 20L)) {
                triggered = true
            }
        }
        assertTrue(triggered)
    }

    @Test
    fun projectSteeringIntentParserHandlesVoiceCommandsWithoutButtonClutter() {
        assertEquals(
            ProjectSteeringIntent.Status,
            NeonAgentOrchestrator.parseSteeringIntent("how's the project going?", hasActiveProject = true)
        )
        assertEquals(
            ProjectSteeringIntent.ShowPreview,
            NeonAgentOrchestrator.parseSteeringIntent("show me what you're working on", hasActiveProject = true)
        )
        assertEquals(
            ProjectSteeringIntent.HidePreview,
            NeonAgentOrchestrator.parseSteeringIntent("hide the preview", hasActiveProject = true)
        )
        assertEquals(
            ProjectSteeringIntent.Pause,
            NeonAgentOrchestrator.parseSteeringIntent("pause the project", hasActiveProject = true)
        )
        assertEquals(
            ProjectSteeringIntent.Resume,
            NeonAgentOrchestrator.parseSteeringIntent("resume the project", hasActiveProject = true)
        )
        assertEquals(
            ProjectSteeringIntent.StopProject,
            NeonAgentOrchestrator.parseSteeringIntent("stop the project", hasActiveProject = true)
        )

        val edit = NeonAgentOrchestrator.parseSteeringIntent(
            "actually make the background darker navy and use SQLite",
            hasActiveProject = true
        )
        assertTrue(edit is ProjectSteeringIntent.Edit)
        assertTrue((edit as ProjectSteeringIntent.Edit).directive.contains("SQLite"))

        // General Q&A while a project is running is NOT hijacked as a project edit
        assertNull(
            NeonAgentOrchestrator.parseSteeringIntent("who invented the diesel engine?", hasActiveProject = true)
        )
        // Edit phrases when no project is active return null
        assertNull(
            NeonAgentOrchestrator.parseSteeringIntent("make the background darker", hasActiveProject = false)
        )
    }

    // ── v1.6.0 QC Tests ──────────────────────────────────────────────────────────────────────

    @Test
    fun topicalLivePhotoRequestsAreNeverHijackedBySteeringParser() {
        // Even with an active project AND existing previewable content, topical photo requests must NOT return ShowPreview
        assertNull(NeonAgentOrchestrator.parseSteeringIntent("pull up live photos of SpaceX launch", hasActiveProject = true, hasPreviewableContent = true))
        assertNull(NeonAgentOrchestrator.parseSteeringIntent("pull up a photo of the hurricane", hasActiveProject = true, hasPreviewableContent = true))
        assertNull(NeonAgentOrchestrator.parseSteeringIntent("show me an image of the eclipse", hasActiveProject = true, hasPreviewableContent = true))
        assertNull(NeonAgentOrchestrator.parseSteeringIntent("bring up latest pictures of the summit", hasActiveProject = true, hasPreviewableContent = true))

        // Photo lookup detector recognizes them cleanly
        assertTrue(NeonAgentOrchestrator.isPhotoLookupIntent("pull up live photos of SpaceX launch"))
        assertTrue(NeonAgentOrchestrator.isPhotoLookupIntent("show me a photo of Mobile Bay"))

        // Workspace preview commands still work as intended
        assertEquals(
            ProjectSteeringIntent.ShowPreview,
            NeonAgentOrchestrator.parseSteeringIntent("show me what you're working on", hasActiveProject = true, hasPreviewableContent = true)
        )
        assertEquals(
            ProjectSteeringIntent.ShowPreview,
            NeonAgentOrchestrator.parseSteeringIntent("pull up the preview", hasActiveProject = true, hasPreviewableContent = true)
        )
        assertEquals(
            ProjectSteeringIntent.HidePreview,
            NeonAgentOrchestrator.parseSteeringIntent("hide the photo", hasActiveProject = true, hasPreviewableContent = true)
        )
    }

    @Test
    fun liveEventPhotoClassificationAndKeywordExtractionStripNoiseCleanly() {
        assertEquals(SearchDecision.AUTO_SEARCH, WebSearchEngine.classifySearchNeed("pull up live photos of SpaceX launch"))
        assertEquals(SearchDecision.AUTO_SEARCH, WebSearchEngine.classifySearchNeed("grab pictures of the Mobile Bay bridge"))
        assertEquals(SearchDecision.AUTO_SEARCH, WebSearchEngine.classifySearchNeed("latest photos of the wildfire"))

        val kw = WebSearchEngine.extractSearchKeywords("pull up live photos of SpaceX launch")
        assertFalse(kw.lowercase().contains("pull"))
        assertFalse(kw.lowercase().contains("photos"))
        assertTrue(kw.contains("SpaceX launch"))
    }

    @Test
    fun multiSourcePhotoParsersAndHtmlNormalizationHandleRealWorldEdgeCases() {
        val engine = WebSearchEngine()

        // 1. Bing News RSS rejects HTML block page and extracts <media:content>
        assertTrue(engine.parseBingNewsRss("<html><body>Access Denied</body></html>", 5).isEmpty())
        val mediaRss = """
            <rss><channel><item>
              <title>SpaceX Starship Liftoff</title>
              <link>https://reuters.com/space/starship</link>
              <description>Booster clears tower.</description>
              <media:content url="https://cdn.reuters.com/starship.jpg" type="image/jpeg" />
            </item></channel></rss>
        """.trimIndent()
        val rssHits = engine.parseBingNewsRss(mediaRss, 5)
        assertEquals(1, rssHits.size)
        assertEquals("https://cdn.reuters.com/starship.jpg", rssHits[0].imageUrl)

        // 2. Bing Images Async HTML decodes entities and enforces query token overlap
        val bingImgHtml = """
            <a m="{&quot;murl&quot;:&quot;https://img.example.com/starship.jpg&quot;,&quot;t&quot;:&quot;SpaceX Starship launch pad&quot;,&quot;purl&quot;:&quot;https://space.com/starship&quot;}"></a>
            <a m="{&quot;murl&quot;:&quot;https://img.example.com/unrelated.jpg&quot;,&quot;t&quot;:&quot;Random cat wallpaper&quot;,&quot;purl&quot;:&quot;https://cats.example.com/cat&quot;}"></a>
        """.trimIndent()
        val imgHits = engine.parseBingImagesAsyncHtml(bingImgHtml, "SpaceX Starship launch", 3)
        assertEquals(1, imgHits.size)
        assertEquals("https://img.example.com/starship.jpg", imgHits[0].imageUrl)

        // 3. Wikimedia Commons returns null cleanly on cirrussearch-too-busy-error
        assertNull(engine.parseWikimediaCommonsJson("""{"error":{"code":"cirrussearch-too-busy-error"}}""", "Starship"))

        // 4. HtmlContentExtractor normalizes HTTP:// case-insensitively, decodes hex entities, and blocks logos
        assertEquals("https://example.com/a.jpg", HtmlContentExtractor.resolveImageUrl("HTTP://example.com/a.jpg", "https://example.com"))
        assertEquals("https://news.example.com/img/event.jpg", HtmlContentExtractor.resolveImageUrl("/img/event.jpg", "https://news.example.com/story"))
        assertNull(HtmlContentExtractor.resolveImageUrl("https://example.com/site-logo.png", "https://example.com"))
        assertEquals("a/b'c", HtmlContentExtractor.decodeEntities("a&#x2F;b&#x27;c"))
    }

    @Test
    fun aiSearchPlannerPromptAndParserWorkForLlama3AndChatMl() {
        val history = listOf(
            ThreadTurn("Tell me about SpaceX Starship", "Starship is SpaceX's heavy-lift rocket.")
        )
        val llamaPrompt = PromptBuilder.buildSearchQueryPlanPrompt(
            userQuery = "Did it catch the booster on the latest launch?",
            historyTurns = history,
            chatTemplate = com.blueocean.ai.engine.ChatTemplate.LLAMA3,
            isVoiceCall = true
        )
        assertTrue(llamaPrompt.contains("<|start_header_id|>system<|end_header_id|>"))
        assertTrue(llamaPrompt.contains("Recent context:"))
        assertTrue(llamaPrompt.contains("Did it catch the booster on the latest launch?"))
        assertTrue(llamaPrompt.endsWith("<|start_header_id|>assistant<|end_header_id|>\n\n"))

        val chatMlPrompt = PromptBuilder.buildSearchQueryPlanPrompt(
            userQuery = "What is the price of Bitcoin right now?",
            chatTemplate = com.blueocean.ai.engine.ChatTemplate.CHATML,
            currentDateLabel = "December 28, 2026"
        )
        assertTrue(chatMlPrompt.contains("<|im_start|>system"))
        assertTrue(chatMlPrompt.contains("Today is December 28, 2026."))
        assertTrue(chatMlPrompt.endsWith("<|im_start|>assistant\n<think>\n"))

        // Single-query & rejection edge cases
        assertNull(WebSearchEngine.parsePlannedSearchDecision("NO_SEARCH"))
        assertNull(WebSearchEngine.parsePlannedSearchDecision("`NO_SEARCH`"))
        assertNull(WebSearchEngine.parsePlannedSearchDecision("NO_SEARCH — no need for SEARCH: anything"))
        assertNull(WebSearchEngine.parsePlannedSearchDecision("<think>Still deciding SEARCH: foo"))
        assertNull(WebSearchEngine.parsePlannedSearchDecision("SEARCH: none needed"))
        assertNull(WebSearchEngine.parsePlannedSearchDecision("   "))
        assertNull(WebSearchEngine.parsePlannedSearchDecision("Just answer from memory."))
        assertEquals(
            "SpaceX Starship latest booster catch",
            WebSearchEngine.parsePlannedSearchDecision("SEARCH: \"SpaceX Starship latest booster catch\".")
        )
        assertEquals(
            "Bitcoin USD price today",
            WebSearchEngine.parsePlannedSearchDecision("<think>Need live price.</think>\n[SEARCH: Bitcoin USD price today]<|eot_id|>")
        )

        // Multi-part / comparison queries
        val multi = WebSearchEngine.parsePlannedSearchQueries(
            """
            1. **SEARCH:** Pixel 10 Pro price battery life
            2. SEARCH: Galaxy S26 Ultra price battery life
            - SEARCH: iOS 18.4 release notes
            - SEARCH: ignored fourth query
            """.trimIndent()
        )
        assertEquals(
            listOf(
                "Pixel 10 Pro price battery life",
                "Galaxy S26 Ultra price battery life",
                "iOS 18.4 release notes"
            ),
            multi
        )

        // Decimal preservation in keyword extraction
        assertTrue(WebSearchEngine.extractSearchKeywords("What's new in iOS 18.4?").contains("18.4"))

        // CitationVerifier multi-cite & orphaned space cleanup
        val citeSources = listOf(
            WebSource(1, "A", "https://a.example", "a.example", "A", "A", "Web"),
            WebSource(2, "B", "https://b.example", "b.example", "B", "B", "Web")
        )
        val verified = CitationVerifier.verify("Facts [1, 9] and arr[0] hold [9] .", citeSources)
        assertEquals("Facts [1] and arr[0] hold.", verified.sanitizedText)
        assertEquals(listOf(1), verified.citedIndices)
        assertEquals(2, verified.strippedPhantomCount)
    }
}
