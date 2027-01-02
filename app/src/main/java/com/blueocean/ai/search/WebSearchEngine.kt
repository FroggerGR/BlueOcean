package com.blueocean.ai.search

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class WebSource(
    val index: Int,
    val title: String,
    val url: String,
    val domain: String,
    val snippet: String,
    val fullText: String,
    val provider: String,
    val imageUrl: String? = null
)

data class WebPhoto(
    val imageUrl: String,
    val caption: String,
    val sourceDomain: String,
    val sourceUrl: String
)

data class SearchConfig(
    val searxngBaseUrl: String = "",
    val braveApiKey: String = "",
    val exaApiKey: String = "",
    val maxResults: Int = 6
)

enum class SearchDecision { AUTO_SEARCH, DEFER_TO_THINKING, NEVER_SEARCH }

data class SearchOutcome(
    val sources: List<WebSource>,
    val providerUsed: String,
    val heroPhoto: WebPhoto? = null,
    val photos: List<WebPhoto> = listOfNotNull(heroPhoto),
    val degradedOffline: Boolean = false,
    val statusNote: String = "",
    val failureReason: String? = null
)

/**
 * Multi-source zero-key HTTPS-443 free meta-search & online photo resolver with:
 * - Smart Search Necessity Gate (never searches "ok.", "who are you", or "what did you say")
 * - Clean punctuation-aware keyword extraction (fixes "ok." -> OK! Magazine pollution)
 * - Time-sensitive news-first ranking (Google News + Bing News ahead of Wikipedia)
 */
class WebSearchEngine(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {
    private val metaClient: OkHttpClient = client.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .build()

    companion object {
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 15; SM-S928U) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val WIKI_UA = "BlueOcean-Android/2.3.0 (local research client)"

        private val conversationalPrefixes = listOf(
            Regex("^(ok|okay|alright|sure|got it|thanks|thank you|hey|hi|hello|yo|please|can you|could you|would you|will you|blueocean)[.,!?:;\\s]+", RegexOption.IGNORE_CASE),
            Regex("^(pull up|bring up|grab|fetch|get me|get|find me|find|show me|display|give me)\\s+(some\\s+|a\\s+|an\\s+|the\\s+)?(live\\s+|latest\\s+|recent\\s+|current\\s+|breaking\\s+|new\\s+)?(photos?|pictures?|images?|pics?)\\s+(of|from|for|about)\\s+", RegexOption.IGNORE_CASE),
            Regex("^(live\\s+|latest\\s+|recent\\s+|current\\s+)?(photos?|pictures?|images?|pics?)\\s+(of|from|for|about)\\s+", RegexOption.IGNORE_CASE),
            Regex("^(search the web|search online|look up|google|find out|tell me|explain|check|summarize|show me|pull up|bring up|write me an essay on|write an essay on|write an essay about|write a report on|write about)(\\s+(and|for|about|me|online|the web|with a photo|with a picture))?[.,!?:;\\s]+", RegexOption.IGNORE_CASE),
            Regex("^(what'?s|what is|whats)\\s+(going on|happening|new)\\s+(with|in|about)\\s+", RegexOption.IGNORE_CASE)
        )

        private val nonSearchAckRegex = Regex(
            "^(ok|okay|k|kk|yes|yeah|yep|yup|no|nope|nah|sure|thanks|thank you|thx|got it|cool|nice|alright|hmm|hi|hey|hello|yo|gm|gn|lol|haha|good morning|good afternoon|good evening|how are you(\\s+today|\\s+doing)?|how('?s|\\s+is)\\s+it\\s+going|how\\s+have\\s+you\\s+been|what'?s\\s+up(\\s+with\\s+you)?|what('?s|\\s+is)\\s+going\\s+on(\\s+with\\s+you)?|what\\s+are\\s+you\\s+up\\s+to|ok cool thanks|bye|goodbye|continue|go on|keep going)[.,!?;:\\s]*$",
            RegexOption.IGNORE_CASE
        )

        private val smallTalkWithYouRegex = Regex(
            "^(?:hey|hi|hello|yo|so|well|anyway)?[,\\s]*(?:how\\s+(?:are\\s+you|have\\s+you\\s+been|is\\s+it\\s+going|'?s\\s+it\\s+going)|what\\s*(?:'?s|\\s+is)\\s+(?:up|new|going\\s+on)\\s+with\\s+you|what\\s+are\\s+you\\s+(?:doing|up\\s+to|thinking))\\b",
            RegexOption.IGNORE_CASE
        )

        private val identityOrMetaRegex = Regex(
            "\\b(who are you|what are you|what'?s your name|your name|what model are you|who made you|who created you|what did you (just )?say|repeat that|say that again|summarize (that|this|above)|explain (that|this) more|tell me about yourself|what do you see|what am i (holding|looking at|pointing at)|can you see (this|me)|read this|what'?s in front of me)\\b",
            RegexOption.IGNORE_CASE
        )

        private val pureMathRegex = Regex(
            "^(?:(?:calculate|compute|solve|what\\s+is)\\s+)?[\\d\\s+\\-*/^()%.,=]+\\??$",
            RegexOption.IGNORE_CASE
        )

        private val codingOrFileRegex = Regex(
            "\\b(write|create|build|generate|refactor|debug|fix|export|make)\\b.{0,32}\\b(python|kotlin|java|javascript|typescript|html|css|sql|bash|json|yaml|csv|markdown|dockerfile|regex|script|function|class|file|app|component|code)\\b",
            RegexOption.IGNORE_CASE
        )

        private val creativeWritingRegex = Regex(
            "\\b(write|compose|draft|tell|invent|make up)\\s+(me\\s+)?(a|an)\\s+(?:[a-z]+\\s+){0,2}(poem|haiku|story|song|joke|rap|letter|email|fairy tale|bedtime story|fictional|novel|dialogue|screenplay|essay)\\b",
            RegexOption.IGNORE_CASE
        )

        private val threadRecallOrEditRegex = Regex(
            "^(make\\s+(it|that|this)|rewrite\\s+(it|that|this)|shorten\\s+(it|that|this)|expand\\s+(it|that|this)|translate\\s+(it|that|this)|turn\\s+(it|that|this)\\s+into|rephrase|bulletize|tl;?dr|fix\\s+the\\s+(typo|tone|grammar))\\b",
            RegexOption.IGNORE_CASE
        )

        private val explicitWebRegex = Regex(
            "\\b(search the web|search online|look up|google|web search|check online|fact[- ]check|find sources|cite sources)\\b",
            RegexOption.IGNORE_CASE
        )

        private val photoRequestRegex = Regex(
            "\\b(pull up|bring up|show me|find|get|grab|fetch|display|give me|with|search for)\\b.{0,24}\\b(photos?|pictures?|images?|pics?)\\b|\\b(live|latest|recent|current|breaking)\\s+(photos?|pictures?|images?|pics?)\\b|\\b(photos?|pictures?|images?|pics?)\\s+(of|from|for|about)\\b",
            RegexOption.IGNORE_CASE
        )

        private val timeSensitiveRegex = Regex(
            "\\b(right now|today|tonight|yesterday|this week|this month|this year|latest|currently|breaking|news|happening|recently|strikes?|striked|struck|bombings?|bombed|bombers?|airstrikes?|attacks?|attacked|raid|raids|missile|missiles|conflict|war|operation|scores|standings|weather|forecast|hurricane|stock price|stock|ticker|crypto|bitcoin|eth|exchange rate|release date|just announced|election|202[5-9])\\b|\\b(current|live|recent|updated?)\\s+(price|prices|news|events|status|results|score|scores|weather|standings|version|release)\\b",
            RegexOption.IGNORE_CASE
        )

        private val realWorldFactualRegex = Regex(
            "\\b(who\\s+(won|is the current|is leading|died|replaced)|what\\s+happened\\s+(to|in|at)|when\\s+(is|does|did).{0,25}(release|launch|start|open|close|end)|how\\s+much\\s+(is|does|cost))\\b",
            RegexOption.IGNORE_CASE
        )

        private val leadingNoiseWords = setOf(
            "ok", "okay", "please", "write", "me", "an", "a", "the", "essay", "about", "on", "of", "for", "and",
            "what", "which", "where", "when", "who", "how", "why", "are", "is", "was", "were", "do", "does", "did",
            "best", "top", "good", "great", "most", "with", "from", "that", "this", "into", "your", "can", "could"
        )

        private val phoneDeviceControlRegex = Regex(
            "\\b(?:flashlight|torch|volume|mute|unmute|set\\s+(?:an?\\s+)?(?:alarm|timer|reminder)|" +
                "(?:my|check|read|what(?:'s|\\s+is)\\s+on\\s+my)\\s+(?:calendar|schedule|events|agenda|notifications?|battery|photos?|gallery|contacts?)|" +
                "what\\s+time\\s+is\\s+it|" +
                "(?:turn|switch)\\s+(?:on|off)\\s+(?:the\\s+|my\\s+)?(?:flashlight|torch|wifi|wi-fi|bluetooth)|" +
                "(?:pause|resume|skip|stop|next|previous)\\s+(?:the\\s+)?(?:music|song|track|playback|audio)|" +
                "open\\s+(?:wifi|wi-fi|bluetooth|display|sound|battery|location|airplane)\\s+settings)\\b",
            RegexOption.IGNORE_CASE
        )

        /**
         * Tier 1 Autonomous Search Classifier:
         * - NEVER_SEARCH for greetings, small talk, identity, pure math, coding/files, creative writing, phone actions/personal data, and follow-up edits.
         * - AUTO_SEARCH for live/news/weather/prices/current events, photo requests, and explicit web lookups.
         * - DEFER_TO_THINKING for ambiguous queries so the model decides on its own whether to invoke web_search.
         */
        fun classifySearchNeed(rawQuery: String): SearchDecision {
            val trimmed = rawQuery.trim()
            if (trimmed.isBlank()) return SearchDecision.NEVER_SEARCH
            if (nonSearchAckRegex.matches(trimmed)) return SearchDecision.NEVER_SEARCH
            if (smallTalkWithYouRegex.containsMatchIn(trimmed)) return SearchDecision.NEVER_SEARCH
            if (identityOrMetaRegex.containsMatchIn(trimmed)) return SearchDecision.NEVER_SEARCH
            if (pureMathRegex.matches(trimmed)) return SearchDecision.NEVER_SEARCH

            val hasExplicitWeb = explicitWebRegex.containsMatchIn(trimmed)
            val isTimeSensitive = timeSensitiveRegex.containsMatchIn(trimmed)
            if (!hasExplicitWeb) {
                if (phoneDeviceControlRegex.containsMatchIn(trimmed)) return SearchDecision.NEVER_SEARCH
                if (threadRecallOrEditRegex.containsMatchIn(trimmed)) return SearchDecision.NEVER_SEARCH
                if (codingOrFileRegex.containsMatchIn(trimmed)) return SearchDecision.NEVER_SEARCH
                if (creativeWritingRegex.containsMatchIn(trimmed) && !(isTimeSensitive && trimmed.contains("essay", ignoreCase = true))) {
                    return SearchDecision.NEVER_SEARCH
                }
            }

            val hasLiveOverride = hasExplicitWeb ||
                photoRequestRegex.containsMatchIn(trimmed) ||
                isTimeSensitive

            if (hasLiveOverride || realWorldFactualRegex.containsMatchIn(trimmed)) {
                val keywords = extractSearchKeywords(trimmed)
                val meaningful = keywords.split(' ').filter { it.length >= 2 && it.lowercase(Locale.US) !in leadingNoiseWords }
                return if (meaningful.isNotEmpty()) SearchDecision.AUTO_SEARCH else SearchDecision.NEVER_SEARCH
            }

            return SearchDecision.DEFER_TO_THINKING
        }

        /** Convenience gate returning true when Tier 1 autonomous classification requires immediate web search. */
        fun shouldSearchWeb(rawQuery: String): Boolean =
            classifySearchNeed(rawQuery) == SearchDecision.AUTO_SEARCH

        fun isTimeSensitiveQuery(rawQuery: String): Boolean =
            timeSensitiveRegex.containsMatchIn(rawQuery)

        fun isPhotoQuery(rawQuery: String): Boolean =
            photoRequestRegex.containsMatchIn(rawQuery)

        /** Converts conversational prompts into crisp search keywords, stripping "ok.", "write me an essay on", etc. */
        fun extractSearchKeywords(rawQuery: String): String {
            var q = rawQuery.trim()
            repeat(4) {
                for (rx in conversationalPrefixes) {
                    q = rx.replace(q, "").trim()
                }
            }
            val cleaned = q
                .replace(Regex("\\b(with a photo|with a picture|include a photo|include a picture|right now|at the moment)\\b", RegexOption.IGNORE_CASE), " ")
                // Preserve dots inside version numbers/decimals (e.g. iOS 18.4, Llama 3.2)
                .replace(Regex("(?<!\\d)[.,?!;:]+|[.,?!;:]+(?!\\d)"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            val words = cleaned.split(" ")
                .filter { it.isNotBlank() }
                .dropWhile { it.lowercase(Locale.US) in leadingNoiseWords }
            return if (words.size > 10) words.take(10).joinToString(" ") else words.joinToString(" ")
        }

        /**
         * Parses 0 to 3 distinct AI-planned search queries from PromptBuilder.buildSearchQueryPlanPrompt().
         * Returns an empty list if the model chose NO_SEARCH or output was invalid/blank.
         */
        fun parsePlannedSearchQueries(modelOutput: String, maxQueries: Int = 3): List<String> {
            val cleaned = modelOutput
                .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
                .replace(Regex("<think>[\\s\\S]*$", RegexOption.IGNORE_CASE), "")
                .replace(Regex("<\\|[^>]+\\|>"), "")
                .trim()
            if (cleaned.isBlank()) return emptyList()

            val lines = cleaned.lines().map { it.trim() }.filter { it.isNotBlank() }
            val anchoredSearchRx = Regex(
                "^(?:[-*•]|\\d+[.)])?\\s*[`*\\[]*SEARCH\\s*[`*]*\\s*:\\s*([^\\]\\n]+)\\]?",
                RegexOption.IGNORE_CASE
            )
            val rejected = setOf("no_search", "none", "none needed", "not needed", "n/a", "na")
            val results = linkedSetOf<String>()
            for (line in lines) {
                if (results.size >= maxQueries) break
                val match = anchoredSearchRx.find(line) ?: continue
                val candidate = match.groupValues[1]
                    .trim()
                    .trim('`', '*', '"', '\'', ']', ' ', '.', ',', ';', ':')
                    .replace(Regex("\\s+"), " ")
                    .take(120)
                if (candidate.length >= 2 && candidate.lowercase(Locale.US) !in rejected) {
                    results += candidate
                }
            }
            return results.toList()
        }

        /** Single-query convenience wrapper returning the first planned query or null for NO_SEARCH. */
        fun parsePlannedSearchDecision(modelOutput: String): String? =
            parsePlannedSearchQueries(modelOutput, maxQueries = 1).firstOrNull()
    }

    /**
     * Extensive Gemini/OpenAI-style Deep Research aggregator:
     * runs 4-6 distinct sub-queries in parallel across Web + News + Wikipedia, deduplicates by URL,
     * and returns up to maxTotalSources full-text readable sources.
     */
    suspend fun deepResearch(
        queries: List<String>,
        config: SearchConfig,
        maxTotalSources: Int = 14
    ): SearchOutcome = withContext(Dispatchers.IO) {
        val cleanQueries = queries.map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.length >= 3 }
            .distinctBy { it.lowercase(Locale.US) }
            .take(6)
        if (cleanQueries.isEmpty()) {
            return@withContext SearchOutcome(emptyList(), "Skipped", null, emptyList(), false, "")
        }
        val perQueryCfg = config.copy(maxResults = 6)
        val outcomes = coroutineScope {
            cleanQueries.map { q ->
                async(Dispatchers.IO) {
                    runCatching { searchAndFetch(q, perQueryCfg, prePlanned = true) }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
        val mergedSources = mutableListOf<WebSource>()
        val seenUrls = HashSet<String>()
        val mergedPhotos = mutableListOf<WebPhoto>()
        for (out in outcomes) {
            for (src in out.sources) {
                val key = src.url.lowercase(Locale.US).substringBefore("#").trimEnd('/')
                if (seenUrls.add(key)) mergedSources += src
            }
            mergedPhotos += out.photos
        }
        val finalSources = mergedSources.take(maxTotalSources).mapIndexed { idx, s -> s.copy(index = idx + 1) }
        val finalPhotos = mergedPhotos.distinctBy { it.imageUrl }.take(4)
        val providers = finalSources.map { it.provider }.distinct().joinToString(" + ").ifBlank { "Offline Local Index" }
        SearchOutcome(
            sources = finalSources,
            providerUsed = providers,
            heroPhoto = finalPhotos.firstOrNull(),
            photos = finalPhotos,
            degradedOffline = finalSources.isEmpty(),
            statusNote = if (finalSources.isEmpty()) "Deep research returned no live sources." else "Deep research gathered ${finalSources.size} sources across ${cleanQueries.size} queries.",
            failureReason = if (finalSources.isEmpty()) "no_results" else null
        )
    }

    suspend fun searchAndFetch(
        query: String,
        config: SearchConfig,
        prePlanned: Boolean = false,
        isTimeSensitiveOverride: Boolean? = null,
        isPhotoOverride: Boolean? = null
    ): SearchOutcome = withContext(Dispatchers.IO) {
        val cleanQuery = if (prePlanned) {
            query.replace(Regex("\\s+"), " ").trim()
        } else {
            extractSearchKeywords(query)
        }
        if (cleanQuery.isBlank()) {
            return@withContext SearchOutcome(emptyList(), "Skipped", null, emptyList(), false, "")
        }
        val isNewsQuery = isTimeSensitiveOverride ?: isTimeSensitiveQuery(query)
        val engineBuckets = mutableListOf<Pair<String, List<WebSource>>>()
        var ddgInstantPhoto: WebPhoto? = null

        if (config.searxngBaseUrl.isNotBlank()) {
            val hits = runCatching { querySearxng(config.searxngBaseUrl, cleanQuery, config.maxResults) }.getOrNull()
            if (!hits.isNullOrEmpty()) engineBuckets += "SearXNG" to hits
        }

        if (engineBuckets.isEmpty() && config.braveApiKey.isNotBlank()) {
            val hits = runCatching { queryBrave(config.braveApiKey, cleanQuery, config.maxResults) }.getOrNull()
            if (!hits.isNullOrEmpty()) engineBuckets += "Brave BYOK" to hits
        }

        val errorCount = AtomicInteger(0)
        val sawTimeout = AtomicBoolean(false)
        val sawNetworkError = AtomicBoolean(false)
        fun recordFailure(e: Throwable) {
            errorCount.incrementAndGet()
            when (e) {
                is java.net.SocketTimeoutException -> sawTimeout.set(true)
                is java.net.UnknownHostException, is java.net.ConnectException, is java.io.IOException -> sawNetworkError.set(true)
            }
        }

        val isPhotoReq = isPhotoOverride ?: isPhotoQuery(query)
        val extraPhotos = mutableListOf<WebPhoto>()

        if (engineBuckets.isEmpty()) {
            coroutineScope {
                val bingWebJob = async { withTimeoutOrNull(4_000L) { runCatching { queryBingWebRss(cleanQuery, 4) }.onFailure(::recordFailure).getOrDefault(emptyList()) } ?: emptyList() }
                val ddgLiteJob = async { withTimeoutOrNull(4_000L) { runCatching { queryDuckDuckGoLite(cleanQuery, 4) }.onFailure(::recordFailure).getOrDefault(emptyList()) } ?: emptyList() }
                val ddgInstantJob = async { withTimeoutOrNull(3_500L) { runCatching { queryDuckDuckGoInstant(cleanQuery) }.onFailure(::recordFailure).getOrNull() } }
                val bingNewsJob: kotlinx.coroutines.Deferred<List<WebSource>>? = if (isNewsQuery) {
                    async { withTimeoutOrNull(4_000L) { runCatching { queryBingNewsRss(cleanQuery, 5) }.onFailure(::recordFailure).getOrDefault(emptyList()) } ?: emptyList() }
                } else null
                val googleNewsJob: kotlinx.coroutines.Deferred<List<WebSource>>? = if (isNewsQuery) {
                    async { withTimeoutOrNull(4_000L) { runCatching { queryGoogleNewsRss(cleanQuery, 5) }.onFailure(::recordFailure).getOrDefault(emptyList()) } ?: emptyList() }
                } else null
                val wikiJob = async { withTimeoutOrNull(4_000L) { runCatching { queryWikipediaWithImages(cleanQuery, 3) }.onFailure(::recordFailure).getOrDefault(emptyList()) } ?: emptyList() }
                val bingImgJob: kotlinx.coroutines.Deferred<List<WebPhoto>>? = if (isPhotoReq || isNewsQuery) {
                    async { withTimeoutOrNull(3_800L) { runCatching { queryBingImagesAsync(cleanQuery, 4) }.getOrDefault(emptyList()) } ?: emptyList() }
                } else null
                val commonsJob: kotlinx.coroutines.Deferred<WebPhoto?>? = if (isPhotoReq) {
                    async {
                        val pq = cleanQuery.split(' ').filter { it.isNotBlank() }.take(6).joinToString(" ")
                        if (pq.length >= 2) withTimeoutOrNull(3_500L) { runCatching { queryWikimediaCommonsPhoto(pq) }.getOrNull() } else null
                    }
                } else null

                val bingWeb = bingWebJob.await()
                val ddgLite = ddgLiteJob.await()
                val ddgInstant = ddgInstantJob.await()
                val bingNews = bingNewsJob?.await().orEmpty()
                val googleNews = googleNewsJob?.await().orEmpty()
                val wiki = wikiJob.await()
                bingImgJob?.await()?.let { extraPhotos.addAll(it) }
                commonsJob?.await()?.let { extraPhotos.add(it) }

                val ddgCombined = buildList {
                    if (ddgInstant?.source != null) add(ddgInstant.source)
                    addAll(ddgLite)
                }
                ddgInstantPhoto = ddgInstant?.photo

                if (isNewsQuery) {
                    // Prioritize live news engines FIRST ahead of evergreen Wikipedia on current-events queries
                    if (bingNews.isNotEmpty()) engineBuckets += "Bing News" to bingNews
                    if (googleNews.isNotEmpty()) engineBuckets += "Google News" to googleNews
                    val nonWikiWeb = bingWeb.filterNot { it.domain.contains("wikipedia.org", ignoreCase = true) }
                    if (nonWikiWeb.isNotEmpty()) engineBuckets += "Bing Web" to nonWikiWeb
                    if (ddgCombined.isNotEmpty()) engineBuckets += "DuckDuckGo" to ddgCombined
                    if (bingNews.size + googleNews.size < 2 && wiki.isNotEmpty()) {
                        engineBuckets += "Wikipedia" to wiki
                    }
                } else {
                    if (bingWeb.isNotEmpty()) engineBuckets += "Bing Web" to bingWeb
                    if (ddgCombined.isNotEmpty()) engineBuckets += "DuckDuckGo" to ddgCombined
                    if (wiki.isNotEmpty()) engineBuckets += "Wikipedia" to wiki
                }
            }
        }

        val queryTokens = cleanQuery.lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 && it !in leadingNoiseWords }
            .toSet()
        val phraseLower = cleanQuery.lowercase(Locale.US)
        val rawInterleaved = interleaveDistinct(engineBuckets.map { it.second }, config.maxResults * 3)
        // Normalize hyphens/slashes so "b2" matches "B-2" and "f35" matches "F-35"
        val normalizedQueryTokens = queryTokens.map { it.replace("-", "") }.toSet()
        val minRequiredHits = when {
            normalizedQueryTokens.size >= 5 -> 2
            normalizedQueryTokens.size >= 2 -> (normalizedQueryTokens.size + 1) / 2
            else -> 1
        }
        val tokenRegexes = normalizedQueryTokens.associateWith { tok ->
            val pattern = if (tok.length in 2..4 && tok.any { it.isLetter() } && tok.any { it.isDigit() }) {
                val letters = tok.takeWhile { it.isLetter() }
                val digits = tok.drop(letters.length)
                if (letters.isNotEmpty() && digits.isNotEmpty()) {
                    "\\b${Regex.escape(letters)}[-\\s]?${Regex.escape(digits)}\\b"
                } else "\\b${Regex.escape(tok)}\\b"
            } else {
                "\\b${Regex.escape(tok)}"
            }
            Regex(pattern, RegexOption.IGNORE_CASE)
        }
        val scoredAll = if (normalizedQueryTokens.isNotEmpty()) {
            rawInterleaved.map { src ->
                val haystack = "${src.title} ${src.snippet} ${src.domain}".lowercase(Locale.US)
                val hits = tokenRegexes.count { (_, rx) -> rx.containsMatchIn(haystack) }
                val coverage = hits.toDouble() / normalizedQueryTokens.size.toDouble()
                val phraseBonus = if (phraseLower.length >= 6 && haystack.contains(phraseLower)) 0.5 else 0.0
                val newsBonus = if (isNewsQuery && src.provider.contains("News", ignoreCase = true)) 0.4 else 0.0
                Triple(src, hits, coverage + phraseBonus + newsBonus)
            }
        } else {
            rawInterleaved.map { Triple(it, 1, 1.0) }
        }
        val strictRanked = scoredAll.filter { it.second >= minRequiredHits }
            .sortedByDescending { it.third }
            .map { it.first }
        // Soft fallback: if strict >=50% dropped every live hit, retain >=1-token matches before declaring offline
        val pool = when {
            strictRanked.isNotEmpty() -> strictRanked
            normalizedQueryTokens.isNotEmpty() -> scoredAll.filter { it.second >= 1 }
                .sortedByDescending { it.third }
                .map { it.first }
            else -> rawInterleaved
        }
        val interleaved = mutableListOf<WebSource>()
        val domainCounts = HashMap<String, Int>()
        for (src in pool) {
            if (interleaved.size >= config.maxResults) break
            val dom = src.domain.lowercase(Locale.US)
            val cnt = domainCounts[dom] ?: 0
            if (cnt >= 2) continue
            interleaved += src
            domainCounts[dom] = cnt + 1
        }
        if (interleaved.size < config.maxResults) {
            for (src in pool) {
                if (interleaved.size >= config.maxResults) break
                if (src !in interleaved) interleaved += src
            }
        }
        val providersUsed = interleaved.map { it.provider }.distinct()

        if (interleaved.isEmpty()) {
            val reason = when {
                sawTimeout.get() && errorCount.get() >= 3 -> "timeout"
                sawNetworkError.get() && errorCount.get() >= 3 -> "dns_or_network"
                else -> "no_results"
            }
            return@withContext SearchOutcome(
                sources = emptyList(),
                providerUsed = "Offline Local Index",
                heroPhoto = null,
                degradedOffline = true,
                statusNote = "Live web search unavailable — using local knowledge & offline cache.",
                failureReason = reason
            )
        }

        val fetchableIndices = interleaved.indices.filter { idx ->
            val u = interleaved[idx].url
            u.startsWith("https://") &&
                !u.contains("news.google.com/rss/articles") &&
                !u.contains("duckduckgo.com/l/") &&
                !u.contains("en.wikipedia.org/wiki/")
        }.take(config.maxResults.coerceIn(4, 10)).toSet()

        val enriched = coroutineScope {
            interleaved.mapIndexed { idx, src ->
                async {
                    if (idx in fetchableIndices) {
                        val fetched = withTimeoutOrNull(3_000L) { runCatching { fetchPageText(src.url) }.getOrNull() }
                        if (fetched != null) {
                            src.copy(
                                index = idx + 1,
                                fullText = if (fetched.cleanText.length > 180) {
                                    "${src.fullText}\n${fetched.cleanText}".trim().take(3600)
                                } else {
                                    src.fullText
                                },
                                snippet = src.snippet.ifBlank { fetched.snippet },
                                imageUrl = fetched.imageUrl ?: src.imageUrl
                            )
                        } else {
                            src.copy(index = idx + 1)
                        }
                    } else {
                        src.copy(index = idx + 1)
                    }
                }
            }.awaitAll()
        }

        val photos = selectBestPhotos(enriched, ddgInstantPhoto, extraPhotos, maxCount = 3)
        val heroPhoto = photos.firstOrNull()

        val providerLabel = providersUsed.joinToString(" · ").ifBlank { "Web" }
        SearchOutcome(
            sources = enriched,
            providerUsed = providerLabel,
            heroPhoto = heroPhoto,
            photos = photos,
            degradedOffline = false,
            statusNote = "Retrieved ${enriched.size} sources via $providerLabel"
        )
    }

    private fun interleaveDistinct(buckets: List<List<WebSource>>, maxResults: Int): List<WebSource> {
        val out = mutableListOf<WebSource>()
        val seenUrls = HashSet<String>()
        val seenTitles = HashSet<String>()
        val maxDepth = buckets.maxOfOrNull { it.size } ?: 0
        for (depth in 0 until maxDepth) {
            for (bucket in buckets) {
                if (out.size >= maxResults) return out
                val item = bucket.getOrNull(depth) ?: continue
                val normUrl = item.url.lowercase().substringBefore("#").trimEnd('/')
                val normTitle = item.title.lowercase().replace(Regex("[^a-z0-9]+"), "").take(36)
                if (normUrl in seenUrls || (normTitle.length >= 12 && normTitle in seenTitles)) continue
                seenUrls += normUrl
                if (normTitle.length >= 12) seenTitles += normTitle
                out += item
            }
        }
        return out
    }

    fun selectBestPhotos(
        sources: List<WebSource>,
        ddgPhoto: WebPhoto? = null,
        extraPhotos: List<WebPhoto> = emptyList(),
        maxCount: Int = 3
    ): List<WebPhoto> {
        val candidates = mutableListOf<WebPhoto>()
        // 1. Direct publisher og:image / non-thumbnail news photos first
        sources.mapNotNull { s ->
            val url = s.imageUrl?.takeIf { it.isNotBlank() && !it.contains("bing.com/th?") } ?: return@mapNotNull null
            WebPhoto(url, s.title, s.domain, s.url)
        }.forEach { candidates += it }
        // 2. Bing News / media:content thumbnails
        sources.mapNotNull { s ->
            val url = s.imageUrl?.takeIf { it.isNotBlank() && it.contains("bing.com/th?") } ?: return@mapNotNull null
            WebPhoto(url, s.title, s.domain, s.url)
        }.forEach { candidates += it }
        // 3. Parallel Bing Images Async & Wikimedia Commons photos
        candidates.addAll(extraPhotos)
        if (ddgPhoto != null) candidates += ddgPhoto

        val out = mutableListOf<WebPhoto>()
        val seen = HashSet<String>()
        for (photo in candidates) {
            if (out.size >= maxCount) break
            val norm = photo.imageUrl.trim().lowercase(Locale.US).substringBefore("#")
            if (!norm.startsWith("https://") || norm in seen) continue
            seen += norm
            out += photo
        }
        return out
    }

    fun parseBingWebRss(xml: String, maxResults: Int): List<WebSource> {
        val itemRegex = Regex("<item>([\\s\\S]*?)</item>", RegexOption.IGNORE_CASE)
        val out = mutableListOf<WebSource>()
        for (m in itemRegex.findAll(xml)) {
            if (out.size >= maxResults) break
            val item = m.groupValues[1]
            val title = extractXmlTag(item, "title")
            val rawLink = extractXmlTag(item, "link").replace("http://", "https://")
            val desc = extractXmlTag(item, "description")
            if (!rawLink.startsWith("https://") || title.isBlank()) continue
            out += WebSource(
                index = out.size + 1,
                title = title,
                url = rawLink,
                domain = HtmlContentExtractor.extractDomain(rawLink),
                snippet = desc.ifBlank { title }.take(280),
                fullText = "$title. ${desc.ifBlank { title }}",
                provider = "Bing Web"
            )
        }
        return out
    }

    fun parseBingNewsRss(xml: String, maxResults: Int): List<WebSource> {
        if (!xml.contains("<item", ignoreCase = true)) return emptyList()
        val itemRegex = Regex("<item>([\\s\\S]*?)</item>", RegexOption.IGNORE_CASE)
        val mediaUrlRegex = Regex("<(?:media:content|media:thumbnail|enclosure)\\b[^>]*\\burl\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
        val out = mutableListOf<WebSource>()
        for (m in itemRegex.findAll(xml)) {
            if (out.size >= maxResults) break
            val item = m.groupValues[1]
            val title = extractXmlTag(item, "title")
            val rawLink = extractXmlTag(item, "link")
            val desc = extractXmlTag(item, "description")
            val pubDate = extractXmlTag(item, "pubDate").take(25)
            val sourceName = extractXmlTag(item, "News:Source")
            val rawNewsImg = extractXmlTag(item, "News:Image").ifBlank {
                mediaUrlRegex.find(item)?.groupValues?.getOrNull(1)?.let { HtmlContentExtractor.decodeEntities(it).trim() }.orEmpty()
            }

            val unwrappedUrl = unwrapQueryParamUrl(rawLink, "url")
                ?.takeIf { it.startsWith("https://") }
                ?: rawLink.replace("http://", "https://")
            if (!unwrappedUrl.startsWith("https://") || title.isBlank()) continue

            val upgradedImg = rawNewsImg
                .takeIf { it.isNotBlank() }
                ?.replace("http://", "https://")
                ?.let { base ->
                    if (base.contains("bing.com/th?") && !base.contains("&w=")) "$base&w=960&h=540&c=14" else base
                }

            val datedSnippet = buildString {
                if (pubDate.isNotBlank()) append("[$pubDate] ")
                if (sourceName.isNotBlank()) append("$sourceName: ")
                append(desc.ifBlank { title })
            }
            out += WebSource(
                index = out.size + 1,
                title = title,
                url = unwrappedUrl,
                domain = sourceName.ifBlank { HtmlContentExtractor.extractDomain(unwrappedUrl) },
                snippet = datedSnippet.take(280),
                fullText = "$title. $datedSnippet",
                provider = "Bing News",
                imageUrl = upgradedImg
            )
        }
        return out
    }

    fun parseGoogleNewsRss(xml: String, maxResults: Int): List<WebSource> {
        val itemRegex = Regex("<item>([\\s\\S]*?)</item>", RegexOption.IGNORE_CASE)
        val sourceTagRegex = Regex("<source[^>]*>([\\s\\S]*?)</source>", RegexOption.IGNORE_CASE)
        val out = mutableListOf<WebSource>()
        for (m in itemRegex.findAll(xml)) {
            if (out.size >= maxResults) break
            val item = m.groupValues[1]
            val title = extractXmlTag(item, "title")
            val link = extractXmlTag(item, "link")
            val pubDate = extractXmlTag(item, "pubDate").take(25)
            val publisher = sourceTagRegex.find(item)?.groupValues?.getOrNull(1)
                ?.let { HtmlContentExtractor.decodeEntities(it).trim() }
                .orEmpty()
            if (!link.startsWith("https://") || title.isBlank()) continue

            val summary = buildString {
                if (pubDate.isNotBlank()) append("[$pubDate] ")
                append(title)
                if (publisher.isNotBlank() && !title.contains(publisher, ignoreCase = true)) {
                    append(" ($publisher)")
                }
            }
            out += WebSource(
                index = out.size + 1,
                title = title,
                url = link,
                domain = publisher.ifBlank { "news.google.com" },
                snippet = summary.take(280),
                fullText = summary,
                provider = "Google News"
            )
        }
        return out
    }

    fun parseWikipediaGeneratorJson(jsonBody: String, maxResults: Int): List<WebSource> {
        val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return emptyList()
        val pagesObj = root.optJSONObject("query")?.optJSONObject("pages") ?: return emptyList()
        val parsed = mutableListOf<Pair<Int, WebSource>>()
        val keys = pagesObj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val p = pagesObj.optJSONObject(key) ?: continue
            val title = p.optString("title").trim()
            val extract = p.optString("extract").replace(Regex("\\s+"), " ").trim()
            val fullUrl = p.optString("fullurl").ifBlank {
                "https://en.wikipedia.org/wiki/${URLEncoder.encode(title.replace(' ', '_'), "UTF-8")}"
            }
            val thumb = p.optJSONObject("thumbnail")?.optString("source")?.takeIf { it.startsWith("https://") }
            val rank = p.optInt("index", 99)
            if (title.isBlank() || extract.isBlank()) continue
            parsed += rank to WebSource(
                index = rank,
                title = title,
                url = fullUrl,
                domain = "en.wikipedia.org",
                snippet = extract.take(280),
                fullText = "$title: $extract",
                provider = "Wikipedia",
                imageUrl = thumb
            )
        }
        return parsed.sortedBy { it.first }.take(maxResults).mapIndexed { i, pair ->
            pair.second.copy(index = i + 1)
        }
    }

    fun parseSearxngJson(jsonBody: String, maxResults: Int): List<WebSource> {
        val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("results") ?: return emptyList()
        val out = mutableListOf<WebSource>()
        for (i in 0 until minOf(arr.length(), maxResults)) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("url")
            if (!url.startsWith("https://")) continue
            val title = obj.optString("title").ifBlank { HtmlContentExtractor.extractDomain(url) }
            val content = obj.optString("content")
            val img = obj.optString("img_src").takeIf { it.startsWith("https://") }
            out += WebSource(
                index = out.size + 1,
                title = title,
                url = url,
                domain = HtmlContentExtractor.extractDomain(url),
                snippet = content.take(260),
                fullText = content,
                provider = "SearXNG",
                imageUrl = img
            )
        }
        return out
    }

    fun parseDuckDuckGoLiteHtml(httpCode: Int, html: String, maxResults: Int): List<WebSource> {
        if (httpCode != 200) return emptyList()
        if (html.contains("anomaly-modal", ignoreCase = true) ||
            html.contains("rate-limiting automated", ignoreCase = true)
        ) {
            return emptyList()
        }
        val linkRegex = Regex(
            "<a[^>]+class=['\"]result-link['\"][^>]+href=['\"]([^'\"]+)['\"][^>]*>([\\s\\S]*?)</a>",
            RegexOption.IGNORE_CASE
        )
        val snipRegex = Regex(
            "<td[^>]+class=['\"]result-snippet['\"][^>]*>([\\s\\S]*?)</td>",
            RegexOption.IGNORE_CASE
        )
        val links = linkRegex.findAll(html).toList()
        val snips = snipRegex.findAll(html).toList()
        val out = mutableListOf<WebSource>()
        var snipIdx = 0
        for (i in links.indices) {
            if (out.size >= maxResults) break
            val linkMatch = links[i]
            val nextLinkStart = links.getOrNull(i + 1)?.range?.first ?: html.length
            while (snipIdx < snips.size && snips[snipIdx].range.first < linkMatch.range.last) {
                snipIdx++
            }
            val pairedSnip = if (snipIdx < snips.size && snips[snipIdx].range.first < nextLinkStart) {
                snips[snipIdx].also { snipIdx++ }
            } else {
                null
            }
            val rawUrl = HtmlContentExtractor.decodeEntities(linkMatch.groupValues[1])
            val normalized = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl
            val cleanUrl = unwrapQueryParamUrl(normalized, "uddg") ?: normalized
            if (!cleanUrl.startsWith("https://")) continue
            val title = HtmlContentExtractor.decodeEntities(linkMatch.groupValues[2].replace(Regex("<[^>]+>"), "")).trim()
            val snippet = pairedSnip?.groupValues?.getOrNull(1)
                ?.let { HtmlContentExtractor.decodeEntities(it.replace(Regex("<[^>]+>"), " ")).replace(Regex("\\s+"), " ").trim() }
                .orEmpty()
            out += WebSource(
                index = out.size + 1,
                title = title.ifBlank { HtmlContentExtractor.extractDomain(cleanUrl) },
                url = cleanUrl,
                domain = HtmlContentExtractor.extractDomain(cleanUrl),
                snippet = snippet.take(260),
                fullText = snippet,
                provider = "DuckDuckGo"
            )
        }
        return out
    }

    private data class DdgInstantResult(
        val source: WebSource?,
        val photo: WebPhoto?
    )

    private fun queryDuckDuckGoInstant(query: String): DdgInstantResult? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://api.duckduckgo.com/?q=$encoded&format=json&no_html=1&skip_disambig=1")
            .header("User-Agent", BROWSER_UA)
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 200) return null
            val root = JSONObject(resp.body?.string().orEmpty())
            val abstractText = root.optString("AbstractText").trim()
            val heading = root.optString("Heading").trim()
            val abstractUrl = root.optString("AbstractURL").trim()
            val rawImg = root.optString("Image").trim()
            val resolvedImg = when {
                rawImg.startsWith("https://") -> rawImg
                rawImg.startsWith("/") -> "https://duckduckgo.com$rawImg"
                else -> null
            }

            val src = if (abstractText.isNotBlank() && abstractUrl.startsWith("https://")) {
                WebSource(
                    index = 1,
                    title = heading.ifBlank { HtmlContentExtractor.extractDomain(abstractUrl) },
                    url = abstractUrl,
                    domain = HtmlContentExtractor.extractDomain(abstractUrl),
                    snippet = abstractText.take(280),
                    fullText = "$heading: $abstractText",
                    provider = "DuckDuckGo",
                    imageUrl = resolvedImg
                )
            } else null

            val photo = if (!resolvedImg.isNullOrBlank()) {
                WebPhoto(
                    imageUrl = resolvedImg,
                    caption = heading.ifBlank { query },
                    sourceDomain = if (abstractUrl.startsWith("https://")) HtmlContentExtractor.extractDomain(abstractUrl) else "duckduckgo.com",
                    sourceUrl = abstractUrl.ifBlank { "https://duckduckgo.com/?q=$encoded" }
                )
            } else null

            return DdgInstantResult(src, photo)
        }
    }

    private fun queryBingWebRss(query: String, maxResults: Int): List<WebSource> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://www.bing.com/search?q=$encoded&format=rss")
            .header("User-Agent", BROWSER_UA)
            .header("Accept", "application/rss+xml, application/xml, text/xml")
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 200) return emptyList()
            return parseBingWebRss(resp.body?.string().orEmpty(), maxResults)
        }
    }

    private fun queryBingNewsRss(query: String, maxResults: Int): List<WebSource> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://www.bing.com/news/search?q=$encoded&format=rss")
            .header("User-Agent", BROWSER_UA)
            .header("Accept", "application/rss+xml, application/xml, text/xml")
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 200) return emptyList()
            return parseBingNewsRss(resp.body?.string().orEmpty(), maxResults)
        }
    }

    private fun queryGoogleNewsRss(query: String, maxResults: Int): List<WebSource> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://news.google.com/rss/search?q=$encoded&hl=en-US&gl=US&ceid=US:en")
            .header("User-Agent", BROWSER_UA)
            .header("Accept", "application/rss+xml, application/xml, text/xml")
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 200) return emptyList()
            return parseGoogleNewsRss(resp.body?.string().orEmpty(), maxResults)
        }
    }

    private fun queryWikipediaWithImages(query: String, maxResults: Int): List<WebSource> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://en.wikipedia.org/w/api.php?action=query&generator=search&gsrsearch=$encoded" +
            "&gsrlimit=$maxResults&prop=extracts|pageimages|info&exintro=1&explaintext=1&exchars=480" +
            "&pithumbsize=900&inprop=url&format=json"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", WIKI_UA)
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 200) return emptyList()
            return parseWikipediaGeneratorJson(resp.body?.string().orEmpty(), maxResults)
        }
    }

    private fun queryWikimediaCommonsPhoto(query: String): WebPhoto? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrnamespace=6&gsrsearch=$encoded&gsrlimit=4&prop=imageinfo&iiprop=url&iiurlwidth=960&format=json"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", WIKI_UA)
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 200) return null
            return parseWikimediaCommonsJson(resp.body?.string().orEmpty(), query)
        }
    }

    private fun extractXmlTag(block: String, tagName: String): String {
        val rx = Regex("<$tagName(?:\\s[^>]*)?>([\\s\\S]*?)</$tagName>", RegexOption.IGNORE_CASE)
        val raw = rx.find(block)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val unCdata = raw.removePrefix("<![CDATA[").removeSuffix("]]>")
        val decoded = HtmlContentExtractor.decodeEntities(unCdata)
        return decoded.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
    }

    private fun unwrapQueryParamUrl(url: String, param: String): String? {
        val rx = Regex("[?&]${Regex.escape(param)}=([^&]*)")
        val encoded = rx.find(url)?.groupValues?.getOrNull(1) ?: return null
        return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
    }

    private fun querySearxng(baseUrl: String, query: String, maxResults: Int): List<WebSource> {
        val cleanBase = baseUrl.trimEnd('/')
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("$cleanBase/search?q=$encoded&format=json")
            .header("User-Agent", BROWSER_UA)
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 200) return emptyList()
            return parseSearxngJson(resp.body?.string().orEmpty(), maxResults)
        }
    }

    private fun queryBrave(apiKey: String, query: String, maxResults: Int): List<WebSource> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://api.search.brave.com/res/v1/web/search?q=$encoded&count=$maxResults")
            .header("User-Agent", BROWSER_UA)
            .header("Accept", "application/json")
            .header("X-Subscription-Token", apiKey.trim())
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 200) return emptyList()
            val root = JSONObject(resp.body?.string().orEmpty())
            val results = root.optJSONObject("web")?.optJSONArray("results") ?: return emptyList()
            val out = mutableListOf<WebSource>()
            for (i in 0 until minOf(results.length(), maxResults)) {
                val obj = results.optJSONObject(i) ?: continue
                val url = obj.optString("url")
                if (!url.startsWith("https://")) continue
                val thumb = obj.optJSONObject("thumbnail")?.optString("src")?.takeIf { it.startsWith("https://") }
                out += WebSource(
                    index = out.size + 1,
                    title = obj.optString("title"),
                    url = url,
                    domain = HtmlContentExtractor.extractDomain(url),
                    snippet = obj.optString("description").take(260),
                    fullText = obj.optString("description"),
                    provider = "Brave BYOK",
                    imageUrl = thumb
                )
            }
            return out
        }
    }

    private fun queryDuckDuckGoLite(query: String, maxResults: Int): List<WebSource> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://lite.duckduckgo.com/lite/?q=$encoded")
            .header("User-Agent", BROWSER_UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Referer", "https://lite.duckduckgo.com/")
            .build()
        client.newCall(req).execute().use { resp ->
            val html = resp.body?.string().orEmpty()
            return parseDuckDuckGoLiteHtml(resp.code, html, maxResults)
        }
    }

    fun parseBingImagesAsyncHtml(html: String, query: String, maxResults: Int = 3): List<WebPhoto> {
        if (html.isBlank()) return emptyList()
        val queryTokens = query.lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 && it !in leadingNoiseWords }
            .toSet()
        val mAttrRegex = Regex("\\bm\\s*=\\s*[\"']([^\"']*murl[^\"']*)[\"']", RegexOption.IGNORE_CASE)
        val out = mutableListOf<WebPhoto>()
        val seen = HashSet<String>()
        for (match in mAttrRegex.findAll(html)) {
            if (out.size >= maxResults) break
            val decoded = HtmlContentExtractor.decodeEntities(match.groupValues[1])
            val obj = runCatching { JSONObject(decoded) }.getOrNull() ?: continue
            val murl = obj.optString("murl").trim().let {
                if (it.startsWith("http://", ignoreCase = true)) "https://" + it.substring(7) else it
            }
            val turl = obj.optString("turl").trim().let {
                if (it.startsWith("http://", ignoreCase = true)) "https://" + it.substring(7) else it
            }
            val rawImg = murl.takeIf { it.startsWith("https://", ignoreCase = true) }
                ?: turl.takeIf { it.startsWith("https://", ignoreCase = true) }
                ?: continue
            val normImg = HtmlContentExtractor.resolveImageUrl(rawImg, "https://www.bing.com") ?: continue
            if (!normImg.startsWith("https://") || normImg.lowercase(Locale.US) in seen) continue
            val title = obj.optString("t").trim().ifBlank { query }
            val pageUrl = obj.optString("purl").trim().ifBlank { normImg }
            // Relevance filter: require >= 1 query token overlap in title/URL so bot-fallback junk is rejected
            if (queryTokens.isNotEmpty()) {
                val hay = "${title.lowercase(Locale.US)} ${pageUrl.lowercase(Locale.US)}"
                if (queryTokens.none { hay.contains(it) }) continue
            }
            seen += normImg.lowercase(Locale.US)
            out += WebPhoto(
                imageUrl = normImg,
                caption = title.take(110),
                sourceDomain = HtmlContentExtractor.extractDomain(pageUrl),
                sourceUrl = pageUrl
            )
        }
        return out
    }

    private fun queryBingImagesAsync(query: String, maxResults: Int = 3): List<WebPhoto> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://www.bing.com/images/async?q=$encoded&first=1&count=8&mmasync=1")
            .header("User-Agent", BROWSER_UA)
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 200) return emptyList()
            val body = resp.body?.source()?.let { src ->
                src.request(384L * 1024L)
                src.buffer.clone().readUtf8()
            }.orEmpty()
            return parseBingImagesAsyncHtml(body, query, maxResults)
        }
    }

    fun parseWikimediaCommonsJson(json: String, fallbackCaption: String): WebPhoto? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (root.has("error")) return null
        val pages = root.optJSONObject("query")?.optJSONObject("pages") ?: return null
        val sortedPages = buildList {
            val keys = pages.keys()
            while (keys.hasNext()) {
                pages.optJSONObject(keys.next())?.let { add(it) }
            }
        }.sortedBy { it.optInt("index", Int.MAX_VALUE) }
        val unsupportedExts = listOf(".svg", ".pdf", ".tif", ".tiff", ".webm", ".ogv")
        for (page in sortedPages) {
            val infoArr = page.optJSONArray("imageinfo") ?: continue
            val info = infoArr.optJSONObject(0) ?: continue
            val thumb = info.optString("thumburl").ifBlank { info.optString("url") }
            val descUrl = info.optString("descriptionurl").ifBlank { thumb }
            val cleanPath = thumb.substringBefore('?').lowercase(Locale.US)
            if (thumb.startsWith("https://") && unsupportedExts.none { cleanPath.endsWith(it) }) {
                val title = page.optString("title").removePrefix("File:").substringBeforeLast('.').ifBlank { fallbackCaption }
                return WebPhoto(
                    imageUrl = thumb,
                    caption = title,
                    sourceDomain = "commons.wikimedia.org",
                    sourceUrl = descUrl
                )
            }
        }
        return null
    }

    fun fetchReadableUrl(url: String): Pair<String, String>? {
        val page = runCatching { fetchPageText(url) }.getOrNull() ?: return null
        return page.title to page.cleanText
    }

    private fun fetchPageText(url: String): ExtractedPage? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_UA)
            .build()
        metaClient.newCall(req).execute().use { resp ->
            if (resp.code != 200) return null
            val contentType = resp.header("Content-Type").orEmpty()
            if (!contentType.contains("text/html", ignoreCase = true) && !contentType.contains("text/plain", ignoreCase = true)) {
                return null
            }
            val raw = resp.body?.source()?.let { src ->
                src.request(256L * 1024L)
                src.buffer.clone().readUtf8()
            }.orEmpty()
            return HtmlContentExtractor.extract(url, raw, maxChars = 4000)
        }
    }
}
