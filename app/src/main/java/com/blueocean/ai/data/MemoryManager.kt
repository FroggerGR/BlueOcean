package com.blueocean.ai.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.ceil

data class UserMemory(
    val id: Long,
    val content: String,
    val normalizedContent: String,
    val category: String,
    val isPinned: Boolean = false,
    val source: String = "user",
    val sourceChatId: Long? = null,
    val tokenCount: Int = MemoryManager.estimateTokens(content),
    val useCount: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
    val lastUsedAtMs: Long? = null
)

data class ParsedImportMemory(
    val content: String,
    val category: String,
    val isDuplicate: Boolean,
    val existingMatch: String? = null
)

sealed class MemorySaveOutcome {
    data class Saved(val memory: UserMemory) : MemorySaveOutcome()
    data class AlreadyExists(val existing: UserMemory) : MemorySaveOutcome()
    data class SimilarExists(val existing: UserMemory) : MemorySaveOutcome()
    data class Rejected(val reason: String) : MemorySaveOutcome()
}

/**
 * Offline-first Gemini / ChatGPT-style persistent memory engine:
 * - Fixed taxonomy (profile, preferences, instructions, projects, people, facts)
 * - Control-tag sanitization & ephemeral noise filtering
 * - Exact + Jaccard near-duplicate prevention
 * - Deterministic "Import from another AI" parser + standardized export prompt
 * - KV-cache-friendly token-budgeted <user_memories> prompt injection
 */
object MemoryManager {

    val VALID_CATEGORIES = listOf(
        "profile",
        "preferences",
        "instructions",
        "projects",
        "people",
        "facts"
    )

    const val EXPORT_FROM_OTHER_AI_PROMPT =
        "List every memory, preference, instruction, and recurring fact you know about me.\n" +
            "Output ONLY a bullet list inside a single code block. One concise fact per bullet.\n" +
            "Format: [category] fact (categories: profile, preferences, instructions, projects, people, facts).\n" +
            "Preserve my exact words where possible. Do not summarize or omit entries."

    private val controlTagRegex = Regex(
        "</?(?:user_memories|think|thought|reasoning|tool_call|tool_response|blueocean_file)[^>]*>|<\\|[^|]+\\|>",
        RegexOption.IGNORE_CASE
    )
    private val bulletPrefixRegex = Regex("^(?:[-*•▪▫–—]+|\\d+[.)])\\s+")
    private val leadingDateTagRegex = Regex("^\\[\\d{4}-\\d{2}-\\d{2}\\]\\s*[-:]?\\s*")
    private val leadingCategoryTagRegex = Regex("^\\[(profile|preferences|instructions|projects|people|facts|imported)\\]\\s*[-:]?\\s*", RegexOption.IGNORE_CASE)
    private val ephemeralRegex = Regex(
        "\\b(right now|at this moment|this message|currently typing|just said|in this chat)\\b",
        RegexOption.IGNORE_CASE
    )
    private val explicitSaveIntentRegex = Regex(
        "\\b(remember\\s+(?:that|this|my|i\\b)|don'?t\\s+forget\\s+(?:that|this|my)|save\\s+(?:this|these|that)\\s+(?:to\\s+)?(?:your\\s+)?memor(?:y|ies)|add\\s+(?:this|these|that)\\s+to\\s+(?:your\\s+)?memor(?:y|ies)|keep\\s+in\\s+mind\\s+that|note\\s+that\\s+i\\b|store\\s+(?:this|these)\\s+in\\s+memor(?:y|ies))\\b",
        RegexOption.IGNORE_CASE
    )
    private val stopWords = setOf(
        "the", "and", "for", "that", "this", "with", "from", "have", "what", "when", "where",
        "which", "about", "into", "your", "just", "make", "tell", "give", "more", "some", "also",
        "then", "than", "them", "they", "been", "were", "will", "would", "could", "should", "user"
    )

    private val whitespaceRegex = Regex("\\s+")
    private val leadingUserRegex = Regex("^(?:the\\s+)?user\\s+")
    private val nonAlnumSpaceRegex = Regex("[^\\p{L}\\p{N}\\s]")
    private val instructionsCatRegex = Regex("\\b(always|never|reply|respond|format|don't use|avoid|keep answers|tone)\\b")
    private val preferencesCatRegex = Regex("\\b(prefer|prefers|likes|loves|hates|favorite|favourite|enjoys|dislikes)\\b")
    private val projectsCatRegex = Regex("\\b(project|building|app|repo|github|startup|working on|developing)\\b")
    private val peopleCatRegex = Regex("\\b(wife|husband|son|daughter|mom|dad|brother|sister|partner|friend|colleague|boss|dog|cat)\\b")
    private val profileCatRegex = Regex("\\b(name is|lives in|located in|from |born in|works as|engineer|developer|age |years old)\\b")

    fun estimateTokens(text: String): Int =
        ceil(text.length / 3.8).toInt().coerceAtLeast(1) + 4

    private fun cleanRawWithoutTruncate(raw: String): String =
        raw.replace(controlTagRegex, " ")
            .replace(whitespaceRegex, " ")
            .trim()

    fun sanitizeContent(raw: String): String =
        cleanRawWithoutTruncate(raw).take(300)

    fun normalizeForDedup(raw: String): String =
        sanitizeContent(raw)
            .lowercase(Locale.US)
            .replace(leadingUserRegex, "")
            .replace(nonAlnumSpaceRegex, " ")
            .replace(whitespaceRegex, " ")
            .trim()

    fun sanitizeCategory(raw: String?): String {
        val norm = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return when (norm) {
            in VALID_CATEGORIES -> norm
            "preference", "style", "tone" -> "preferences"
            "instruction", "rule", "rules" -> "instructions"
            "project", "work" -> "projects"
            "person", "family", "friend", "contacts" -> "people"
            "bio", "identity", "about" -> "profile"
            else -> "facts"
        }
    }

    fun inferCategory(content: String): String {
        val lower = content.lowercase(Locale.US)
        return when {
            instructionsCatRegex.containsMatchIn(lower) -> "instructions"
            preferencesCatRegex.containsMatchIn(lower) -> "preferences"
            projectsCatRegex.containsMatchIn(lower) -> "projects"
            peopleCatRegex.containsMatchIn(lower) -> "people"
            profileCatRegex.containsMatchIn(lower) -> "profile"
            else -> "facts"
        }
    }

    fun validateForSave(content: String, allowLongImport: Boolean = false): String? {
        val normalized = cleanRawWithoutTruncate(content)
        if (normalized.length < 4) return "Memory is too short."
        if (!allowLongImport && normalized.length > 300) return "Memory exceeds 300-character limit."
        if (normalized.endsWith("?")) return "Questions are not durable memories."
        if (!allowLongImport && ephemeralRegex.containsMatchIn(normalized)) {
            return "Ephemeral/temporary state is not saved as a long-term memory."
        }
        return null
    }

    fun tokenJaccard(aNorm: String, bNorm: String): Double {
        if (aNorm.isBlank() || bNorm.isBlank()) return 0.0
        if (aNorm == bNorm) return 1.0
        val setA = aNorm.split(' ').filter { it.length >= 2 }.toSet()
        val setB = bNorm.split(' ').filter { it.length >= 2 }.toSet()
        if (setA.isEmpty() || setB.isEmpty()) return 0.0
        val inter = setA.intersect(setB).size.toDouble()
        val union = setA.union(setB).size.toDouble()
        return if (union > 0.0) inter / union else 0.0
    }

    fun findDuplicateOrSimilar(
        candidateNorm: String,
        existing: List<UserMemory>
    ): Pair<Boolean, UserMemory?> {
        if (candidateNorm.isBlank()) return false to null
        existing.firstOrNull { it.normalizedContent == candidateNorm }?.let {
            return true to it
        }
        val similar = existing.maxByOrNull { tokenJaccard(candidateNorm, it.normalizedContent) }
        if (similar != null && tokenJaccard(candidateNorm, similar.normalizedContent) >= 0.78) {
            return false to similar
        }
        return false to null
    }

    /**
     * Deterministic client-side parser for pasting exported memories from ChatGPT, Gemini, or Claude.
     * Strips markdown code fences, bullet markers, optional [YYYY-MM-DD] and [category] tags, and
     * flags duplicates against existing saved memories.
     */
    fun parseImportedMemories(
        rawText: String,
        existing: List<UserMemory>
    ): List<ParsedImportMemory> {
        if (rawText.isBlank()) return emptyList()
        val stripped = rawText
            .replace(Regex("```[a-zA-Z0-9_-]*\\s*"), "")
            .replace("```", "")

        val lines = stripped.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }

        val parsed = mutableListOf<ParsedImportMemory>()
        val seenNorms = HashSet<String>()
        var currentSectionCat: String? = null

        for (rawLine in lines) {
            if (rawLine.startsWith("#")) {
                val heading = rawLine.trimStart('#').trim().lowercase(Locale.US)
                currentSectionCat = if (heading in VALID_CATEGORIES || heading in setOf("bio", "identity", "about", "preference", "instruction", "rules", "project", "work", "family", "contacts")) {
                    sanitizeCategory(heading)
                } else null
                continue
            }
            if (rawLine.matches(Regex("^[-_=*]{3,}$"))) continue
            var line = bulletPrefixRegex.replace(rawLine, "").trim()
            line = leadingDateTagRegex.replace(line, "").trim()
            var explicitCat: String? = null
            val catMatch = leadingCategoryTagRegex.find(line)
            if (catMatch != null) {
                explicitCat = sanitizeCategory(catMatch.groupValues[1])
                line = line.substring(catMatch.range.last + 1).trim()
            }
            val clean = sanitizeContent(line)
            if (clean.length < 4 || clean.endsWith("?")) continue
            // Skip generic intro/outro lines from AI exports
            val lower = clean.lowercase(Locale.US)
            if (lower.startsWith("here is") || lower.startsWith("here are") || lower.startsWith("sure,") || lower.startsWith("below is")) {
                continue
            }
            val norm = normalizeForDedup(clean)
            if (norm.isBlank() || !seenNorms.add(norm)) continue

            val (isExact, match) = findDuplicateOrSimilar(norm, existing)
            val isDup = isExact || match != null
            val cat = explicitCat ?: currentSectionCat ?: inferCategory(clean)
            parsed += ParsedImportMemory(
                content = clean,
                category = cat,
                isDuplicate = isDup,
                existingMatch = match?.content
            )
        }
        return parsed
    }

    /** True when the user explicitly asks to remember/save facts in chat (helps catch 2B models that forget tool calls). */
    fun hasExplicitSaveIntent(userMessage: String): Boolean =
        explicitSaveIntentRegex.containsMatchIn(userMessage)

    /** True when the user pasted a multi-item memory export list directly into chat. */
    private val sectionHeaderRegex = Regex(
        """^#{1,3}\s+(?:profile|preferences|instructions|projects|people|facts|memories)\b""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Deterministic fallback when a user explicitly says "Remember that ..." / "Don't forget ..."
     * and a small on-device model omits the save_memory tool call.
     */
    fun extractFallbackMemoryFromExplicitIntent(userMessage: String): String? {
        if (!hasExplicitSaveIntent(userMessage)) return null
        val cleaned = userMessage.trim()
            .replace(
                Regex("""^(?:please\s+)?(?:remember\s+that|remember\s+to|don['’]t\s+forget\s+that|don['’]t\s+forget|save\s+(?:this\s+)?to\s+(?:your\s+)?memor(?:y|ies)|add\s+(?:this\s+)?to\s+(?:your\s+)?memor(?:y|ies)|note\s+that|keep\s+in\s+mind\s+that)\s*[:,-]?\s*""", RegexOption.IGNORE_CASE),
                ""
            )
            .trim()
        val sanitized = sanitizeContent(cleaned)
        if (validateForSave(sanitized) != null) return null
        return sanitized
    }

    /** Token-set Jaccard similarity in [0.0, 1.0] for memory deduplication and consolidation. */
    fun jaccardSimilarity(a: String, b: String): Double {
        val ta = a.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length >= 2 }.toSet()
        val tb = b.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length >= 2 }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val inter = ta.intersect(tb).size.toDouble()
        val union = (ta.size + tb.size - inter)
        return if (union <= 0.0) 0.0 else inter / union
    }

    fun looksLikeBulkMemoryPaste(userMessage: String): Boolean {
        val hasMemoryHeaders = userMessage.lines().any { sectionHeaderRegex.containsMatchIn(it.trim()) }
        if (!hasExplicitSaveIntent(userMessage) && !hasMemoryHeaders) return false
        val bulletLines = userMessage.lines().count { line ->
            val t = line.trim()
            t.length >= 6 && (bulletPrefixRegex.containsMatchIn(t) || leadingCategoryTagRegex.containsMatchIn(t))
        }
        return bulletLines >= 3
    }

    /**
     * Builds a compact, KV-cache-friendly <user_memories> block within ~7% of contextTokens:
     * - Tier 1: Pinned + profile + instructions sorted deterministically by id ASC
     * - Tier 2: Dynamic keyword-matched memories from the current user query
     */
    fun buildMemoriesPromptBlock(
        allMemories: List<UserMemory>,
        currentQuery: String,
        contextTokens: Int
    ): Pair<String, List<Long>> {
        if (allMemories.isEmpty()) return "" to emptyList()

        val totalBudget = when {
            contextTokens >= 12000 -> 900
            contextTokens >= 7000 -> 550
            else -> 320
        }
        val tier1Budget = (totalBudget * 0.58).toInt()
        val tier2Budget = totalBudget - tier1Budget

        val tier1Candidates = allMemories
            .filter { it.isPinned || it.category == "profile" || it.category == "instructions" }
            .sortedBy { it.id }

        val selected = mutableListOf<UserMemory>()
        val selectedIds = HashSet<Long>()
        var usedTokens = 0

        for (mem in tier1Candidates) {
            if (usedTokens + mem.tokenCount > tier1Budget && selected.isNotEmpty()) break
            selected += mem
            selectedIds += mem.id
            usedTokens += mem.tokenCount
        }

        val queryKeywords = currentQuery.lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in stopWords }
            .toSet()

        if (queryKeywords.isNotEmpty()) {
            val remaining = allMemories.filter { it.id !in selectedIds }
            val now = System.currentTimeMillis()
            val scored = remaining.mapNotNull { mem ->
                val memWords = mem.normalizedContent.split(' ').filter { it.length >= 3 }.toSet()
                val hits = queryKeywords.count { kw -> memWords.any { w -> w.startsWith(kw) || kw.startsWith(w) } }
                if (hits == 0) return@mapNotNull null
                val ageDays = ((now - mem.updatedAtMs).coerceAtLeast(0L) / 86_400_000.0)
                val recency = 1.0 / (1.0 + ageDays / 30.0)
                val freq = (mem.useCount / 10.0).coerceAtMost(1.0)
                val score = hits * 1.0 + 0.25 * recency + 0.15 * freq
                mem to score
            }.sortedByDescending { it.second }

            var tier2Used = 0
            for ((mem, _) in scored) {
                if (tier2Used + mem.tokenCount > tier2Budget) continue
                selected += mem
                selectedIds += mem.id
                tier2Used += mem.tokenCount
            }
        }

        if (selected.isEmpty()) return "" to emptyList()
        val block = buildString {
            append("<user_memories>\n")
            selected.forEach { m ->
                append("[").append(m.id).append("] (").append(m.category).append(") ")
                append(m.content).append("\n")
            }
            append("</user_memories>")
        }
        return block to selected.map { it.id }
    }

    fun exportToJson(memories: List<UserMemory>): String {
        val root = JSONObject()
        root.put("schemaVersion", 1)
        root.put("exportedAt", System.currentTimeMillis())
        val arr = JSONArray()
        for (m in memories) {
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("content", m.content)
                    put("category", m.category)
                    put("isPinned", m.isPinned)
                    put("source", m.source)
                    put("createdAt", m.createdAtMs)
                    put("updatedAt", m.updatedAtMs)
                }
            )
        }
        root.put("memories", arr)
        return root.toString(2)
    }
}
