package com.blueocean.ai.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.blueocean.ai.engine.CanvasPayload
import com.blueocean.ai.engine.CanvasPreviewEngine
import com.blueocean.ai.engine.FileArtifactEngine
import com.blueocean.ai.engine.GeneratedArtifact
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.search.WebSource
import org.json.JSONArray
import org.json.JSONObject

enum class AgentTaskStatus(val label: String) {
    PENDING("PENDING"),
    NEEDS_APPROVAL("NEEDS YOU"),
    RUNNING("RUNNING"),
    VERIFIED("VERIFIED"),
    DENIED("DENIED")
}

data class AgentTaskRecord(
    val id: Long,
    val title: String,
    val role: String,
    val status: AgentTaskStatus,
    val progress: Float,
    val detail: String,
    val createdAtMs: Long
)

data class StoredChunk(
    val id: Long,
    val sourceTitle: String,
    val sourceUrl: String,
    val domain: String,
    val body: String
)

data class ThreadSummary(
    val id: Long,
    val title: String,
    val updatedAtMs: Long,
    val sessionMode: SessionMode = SessionMode.CHAT
)

data class StoredMessage(
    val id: Long,
    val threadId: Long,
    val question: String,
    val answer: String,
    val sources: List<WebSource>,
    val artifacts: List<GeneratedArtifact>,
    val heroPhoto: WebPhoto?,
    val statusLine: String,
    val tokensPerSec: Double,
    val canvasPayload: CanvasPayload? = null
)

/**
 * Single-file SQLite WAL + FTS4 database (compatible with stock Android / Samsung SQLite)
 * storing persistent threads, messages + sources + hero web photos + generated file artifacts,
 * Swarm Task Board, persistent User Memories (v7), learned rules, and offline RAG knowledge chunks.
 */
class BlueOceanDb(context: Context) : SQLiteOpenHelper(context, "blueocean.db", null, 7) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching { db.enableWriteAheadLogging() }
        runCatching { db.rawQuery("PRAGMA busy_timeout = 5000;", null).use { it.moveToFirst() } }
        runCatching { db.rawQuery("PRAGMA synchronous = NORMAL;", null).use { it.moveToFirst() } }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS threads (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                session_mode TEXT NOT NULL DEFAULT 'CHAT',
                updated_at INTEGER NOT NULL
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                thread_id INTEGER NOT NULL,
                question TEXT NOT NULL,
                answer TEXT NOT NULL,
                sources_json TEXT NOT NULL DEFAULT '[]',
                artifacts_json TEXT NOT NULL DEFAULT '[]',
                hero_photo_json TEXT NOT NULL DEFAULT '',
                canvas_json TEXT NOT NULL DEFAULT '',
                status_line TEXT NOT NULL DEFAULT '',
                tokens_per_sec REAL NOT NULL DEFAULT 0.0,
                created_at INTEGER NOT NULL
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS swarm_tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                role TEXT NOT NULL,
                status TEXT NOT NULL,
                progress REAL NOT NULL DEFAULT 0.0,
                detail TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS learned_skills (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                rule_text TEXT NOT NULL,
                created_at INTEGER NOT NULL
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS knowledge_chunks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source_title TEXT NOT NULL,
                source_url TEXT NOT NULL,
                domain TEXT NOT NULL,
                body TEXT NOT NULL,
                created_at INTEGER NOT NULL
            );
            """.trimIndent()
        )
        runCatching {
            db.execSQL(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS knowledge_fts
                USING fts4(source_title, body);
                """.trimIndent()
            )
        }
        createMemoriesTables(db)
    }

    private fun createMemoriesTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS user_memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                content TEXT NOT NULL,
                normalized_content TEXT NOT NULL,
                category TEXT NOT NULL DEFAULT 'facts',
                is_pinned INTEGER NOT NULL DEFAULT 0,
                source TEXT NOT NULL DEFAULT 'user',
                source_chat_id INTEGER,
                token_count INTEGER NOT NULL DEFAULT 12,
                use_count INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                last_used_at INTEGER
            );
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_category ON user_memories(category);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_pinned ON user_memories(is_pinned);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_updated ON user_memories(updated_at);")
        runCatching {
            db.execSQL(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS user_memories_fts
                USING fts4(content, category);
                """.trimIndent()
            )
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) {
            runCatching { db.execSQL("DROP TABLE IF EXISTS knowledge_fts;") }
            onCreate(db)
        }
        if (oldVersion < 4) {
            runCatching { db.execSQL("ALTER TABLE threads ADD COLUMN session_mode TEXT NOT NULL DEFAULT 'CHAT';") }
            runCatching { db.execSQL("ALTER TABLE messages ADD COLUMN artifacts_json TEXT NOT NULL DEFAULT '[]';") }
        }
        if (oldVersion < 5) {
            runCatching { db.execSQL("ALTER TABLE messages ADD COLUMN hero_photo_json TEXT NOT NULL DEFAULT '';") }
        }
        if (oldVersion < 6) {
            runCatching { db.execSQL("ALTER TABLE messages ADD COLUMN canvas_json TEXT NOT NULL DEFAULT ''") }
        }
        if (oldVersion < 7) {
            createMemoriesTables(db)
            // Migrate any legacy /learn rules into persistent user_memories
            runCatching {
                db.query("learned_skills", arrayOf("rule_text", "created_at"), null, null, null, null, "id ASC").use { c ->
                    while (c.moveToNext()) {
                        val rule = MemoryManager.sanitizeContent(c.getString(0))
                        val created = c.getLong(1)
                        if (rule.length >= 4) {
                            val norm = MemoryManager.normalizeForDedup(rule)
                            val cv = ContentValues().apply {
                                put("content", rule)
                                put("normalized_content", norm)
                                put("category", "instructions")
                                put("is_pinned", 1)
                                put("source", "migrated")
                                put("token_count", MemoryManager.estimateTokens(rule))
                                put("use_count", 0)
                                put("created_at", created)
                                put("updated_at", created)
                            }
                            val id = db.insert("user_memories", null, cv)
                            if (id > 0) {
                                runCatching {
                                    db.execSQL(
                                        "INSERT INTO user_memories_fts(docid, content, category) VALUES (?, ?, ?)",
                                        arrayOf(id, rule, "instructions")
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- Persistent User Memories CRUD ----

    fun listMemories(category: String? = null, limit: Int = 200): List<UserMemory> {
        val out = mutableListOf<UserMemory>()
        val sel = if (!category.isNullOrBlank() && category != "all") "category = ?" else null
        val args = if (sel != null) arrayOf(category) else null
        readableDatabase.query(
            "user_memories",
            null,
            sel,
            args,
            null,
            null,
            "is_pinned DESC, updated_at DESC",
            limit.toString()
        ).use { c ->
            while (c.moveToNext()) {
                out += cursorToMemory(c)
            }
        }
        return out
    }

    fun searchMemories(query: String, limit: Int = 50): List<UserMemory> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return listMemories(limit = limit)
        val tokens = trimmed.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }.take(6)
        if (tokens.isEmpty()) return listMemories(limit = limit)
        val ftsQuery = tokens.joinToString(" OR ") { "$it*" }
        val out = mutableListOf<UserMemory>()
        runCatching {
            readableDatabase.rawQuery(
                """
                SELECT m.*
                FROM user_memories_fts f
                JOIN user_memories m ON m.id = f.docid
                WHERE user_memories_fts MATCH ?
                ORDER BY m.is_pinned DESC, m.updated_at DESC
                LIMIT ?
                """.trimIndent(),
                arrayOf(ftsQuery, limit.toString())
            ).use { c ->
                while (c.moveToNext()) out += cursorToMemory(c)
            }
        }
        if (out.isEmpty()) {
            val like = "%${tokens.first()}%"
            runCatching {
                readableDatabase.rawQuery(
                    """
                    SELECT * FROM user_memories
                    WHERE lower(content) LIKE ? OR lower(category) LIKE ?
                    ORDER BY is_pinned DESC, updated_at DESC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(like, like, limit.toString())
                ).use { c ->
                    while (c.moveToNext()) out += cursorToMemory(c)
                }
            }
        }
        return out
    }

    fun saveMemory(
        content: String,
        category: String? = null,
        isPinned: Boolean = false,
        source: String = "user",
        sourceChatId: Long? = null,
        allowLongImport: Boolean = false
    ): MemorySaveOutcome {
        val clean = MemoryManager.sanitizeContent(content)
        val rejection = MemoryManager.validateForSave(clean, allowLongImport = allowLongImport)
        if (rejection != null) return MemorySaveOutcome.Rejected(rejection)

        val norm = MemoryManager.normalizeForDedup(clean)
        val existing = listMemories(limit = 300)
        val (isExact, match) = MemoryManager.findDuplicateOrSimilar(norm, existing)
        if (isExact && match != null) return MemorySaveOutcome.AlreadyExists(match)
        if (match != null) return MemorySaveOutcome.SimilarExists(match)

        val cat = if (!category.isNullOrBlank()) MemoryManager.sanitizeCategory(category) else MemoryManager.inferCategory(clean)
        val now = System.currentTimeMillis()
        val tok = MemoryManager.estimateTokens(clean)
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("content", clean)
            put("normalized_content", norm)
            put("category", cat)
            put("is_pinned", if (isPinned) 1 else 0)
            put("source", source)
            if (sourceChatId != null) put("source_chat_id", sourceChatId)
            put("token_count", tok)
            put("use_count", 0)
            put("created_at", now)
            put("updated_at", now)
        }
        val id = db.insert("user_memories", null, cv)
        if (id <= 0L) return MemorySaveOutcome.Rejected("Database insert failed.")
        runCatching {
            db.execSQL(
                "INSERT INTO user_memories_fts(docid, content, category) VALUES (?, ?, ?)",
                arrayOf(id, clean, cat)
            )
        }
        return MemorySaveOutcome.Saved(
            UserMemory(
                id = id,
                content = clean,
                normalizedContent = norm,
                category = cat,
                isPinned = isPinned,
                source = source,
                sourceChatId = sourceChatId,
                tokenCount = tok,
                useCount = 0,
                createdAtMs = now,
                updatedAtMs = now
            )
        )
    }

    fun updateMemory(
        id: Long,
        newContent: String? = null,
        newCategory: String? = null,
        isPinned: Boolean? = null
    ): Boolean {
        val current = listMemories(limit = 400).firstOrNull { it.id == id } ?: return false
        val clean = newContent?.let { MemoryManager.sanitizeContent(it) } ?: current.content
        if (clean.length < 4) return false
        val norm = MemoryManager.normalizeForDedup(clean)
        val cat = newCategory?.let { MemoryManager.sanitizeCategory(it) } ?: current.category
        val pinned = isPinned ?: current.isPinned
        val now = System.currentTimeMillis()
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("content", clean)
            put("normalized_content", norm)
            put("category", cat)
            put("is_pinned", if (pinned) 1 else 0)
            put("token_count", MemoryManager.estimateTokens(clean))
            put("updated_at", now)
        }
        val rows = db.update("user_memories", cv, "id = ?", arrayOf(id.toString()))
        if (rows > 0) {
            runCatching {
                db.execSQL("DELETE FROM user_memories_fts WHERE docid = ?", arrayOf(id))
                db.execSQL(
                    "INSERT INTO user_memories_fts(docid, content, category) VALUES (?, ?, ?)",
                    arrayOf(id, clean, cat)
                )
            }
        }
        return rows > 0
    }

    fun deleteMemory(id: Long): Boolean {
        val db = writableDatabase
        val rows = db.delete("user_memories", "id = ?", arrayOf(id.toString()))
        runCatching { db.execSQL("DELETE FROM user_memories_fts WHERE docid = ?", arrayOf(id)) }
        return rows > 0
    }

    fun clearAllMemories() {
        val db = writableDatabase
        db.delete("user_memories", null, null)
        runCatching { db.execSQL("DELETE FROM user_memories_fts;") }
    }

    fun recordMemoryUsage(ids: List<Long>) {
        if (ids.isEmpty()) return
        val now = System.currentTimeMillis()
        val db = writableDatabase
        runCatching {
            db.beginTransaction()
            try {
                for (id in ids) {
                    db.execSQL(
                        "UPDATE user_memories SET use_count = use_count + 1, last_used_at = ? WHERE id = ?",
                        arrayOf(now, id)
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun cursorToMemory(c: android.database.Cursor): UserMemory {
        val chatIdx = c.getColumnIndex("source_chat_id")
        val lastUsedIdx = c.getColumnIndex("last_used_at")
        return UserMemory(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            content = c.getString(c.getColumnIndexOrThrow("content")),
            normalizedContent = c.getString(c.getColumnIndexOrThrow("normalized_content")),
            category = c.getString(c.getColumnIndexOrThrow("category")),
            isPinned = c.getInt(c.getColumnIndexOrThrow("is_pinned")) == 1,
            source = c.getString(c.getColumnIndexOrThrow("source")),
            sourceChatId = if (chatIdx >= 0 && !c.isNull(chatIdx)) c.getLong(chatIdx) else null,
            tokenCount = c.getInt(c.getColumnIndexOrThrow("token_count")),
            useCount = c.getInt(c.getColumnIndexOrThrow("use_count")),
            createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at")),
            updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at")),
            lastUsedAtMs = if (lastUsedIdx >= 0 && !c.isNull(lastUsedIdx)) c.getLong(lastUsedIdx) else null
        )
    }

    // ---- Threads & Messages ----

    fun createThread(title: String, sessionMode: SessionMode = SessionMode.CHAT): Long {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("title", title.take(80))
            put("session_mode", sessionMode.name)
            put("updated_at", now)
        }
        return writableDatabase.insert("threads", null, cv)
    }

    fun getThreadMode(threadId: Long): SessionMode {
        return runCatching {
            readableDatabase.query(
                "threads",
                arrayOf("session_mode"),
                "id = ?",
                arrayOf(threadId.toString()),
                null,
                null,
                null
            ).use { c ->
                if (c.moveToFirst()) {
                    runCatching { SessionMode.valueOf(c.getString(0)) }.getOrDefault(SessionMode.CHAT)
                } else {
                    SessionMode.CHAT
                }
            }
        }.getOrDefault(SessionMode.CHAT)
    }

    fun listThreads(limit: Int = 20): List<ThreadSummary> {
        val out = mutableListOf<ThreadSummary>()
        readableDatabase.query("threads", null, null, null, null, null, "updated_at DESC", limit.toString()).use { c ->
            val modeIdx = c.getColumnIndex("session_mode")
            while (c.moveToNext()) {
                val modeName = if (modeIdx >= 0) c.getString(modeIdx) else "CHAT"
                out += ThreadSummary(
                    id = c.getLong(c.getColumnIndexOrThrow("id")),
                    title = c.getString(c.getColumnIndexOrThrow("title")),
                    updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at")),
                    sessionMode = runCatching { SessionMode.valueOf(modeName) }.getOrDefault(SessionMode.CHAT)
                )
            }
        }
        return out
    }

    fun saveMessage(
        threadId: Long,
        question: String,
        answer: String,
        sources: List<WebSource>,
        artifacts: List<GeneratedArtifact>,
        heroPhoto: WebPhoto?,
        statusLine: String,
        tokensPerSec: Double,
        canvasPayload: CanvasPayload? = null
    ): Long {
        val now = System.currentTimeMillis()
        val arr = JSONArray()
        for (s in sources) {
            arr.put(
                JSONObject().apply {
                    put("index", s.index)
                    put("title", s.title)
                    put("url", s.url)
                    put("domain", s.domain)
                    put("snippet", s.snippet)
                    put("provider", s.provider)
                    if (!s.imageUrl.isNullOrBlank()) put("imageUrl", s.imageUrl)
                }
            )
        }
        val photoJson = heroPhoto?.let { p ->
            JSONObject().apply {
                put("imageUrl", p.imageUrl)
                put("caption", p.caption)
                put("sourceDomain", p.sourceDomain)
                put("sourceUrl", p.sourceUrl)
            }.toString()
        }.orEmpty()

        val cv = ContentValues().apply {
            put("thread_id", threadId)
            put("question", question)
            put("answer", answer)
            put("sources_json", arr.toString())
            put("artifacts_json", FileArtifactEngine.toJson(artifacts))
            put("hero_photo_json", photoJson)
            put("canvas_json", canvasPayload?.let { CanvasPreviewEngine.toJson(it) }.orEmpty())
            put("status_line", statusLine)
            put("tokens_per_sec", tokensPerSec)
            put("created_at", now)
        }
        val id = writableDatabase.insert("messages", null, cv)
        val tcv = ContentValues().apply { put("updated_at", now) }
        writableDatabase.update("threads", tcv, "id = ?", arrayOf(threadId.toString()))
        return id
    }

    fun listMessages(threadId: Long): List<StoredMessage> {
        val out = mutableListOf<StoredMessage>()
        readableDatabase.query(
            "messages",
            null,
            "thread_id = ?",
            arrayOf(threadId.toString()),
            null,
            null,
            "id ASC"
        ).use { c ->
            val artifactsIdx = c.getColumnIndex("artifacts_json")
            val photoIdx = c.getColumnIndex("hero_photo_json")
            val canvasIdx = c.getColumnIndex("canvas_json")
            while (c.moveToNext()) {
                val sourcesJson = c.getString(c.getColumnIndexOrThrow("sources_json"))
                val artifactsJson = if (artifactsIdx >= 0) c.getString(artifactsIdx) else "[]"
                val photoJson = if (photoIdx >= 0) c.getString(photoIdx) else ""
                val canvasJson = if (canvasIdx >= 0) c.getString(canvasIdx) else ""
                out += StoredMessage(
                    id = c.getLong(c.getColumnIndexOrThrow("id")),
                    threadId = threadId,
                    question = c.getString(c.getColumnIndexOrThrow("question")),
                    answer = c.getString(c.getColumnIndexOrThrow("answer")),
                    sources = parseSourcesJson(sourcesJson),
                    artifacts = FileArtifactEngine.fromJson(artifactsJson),
                    heroPhoto = parsePhotoJson(photoJson),
                    statusLine = c.getString(c.getColumnIndexOrThrow("status_line")),
                    tokensPerSec = c.getDouble(c.getColumnIndexOrThrow("tokens_per_sec")),
                    canvasPayload = CanvasPreviewEngine.fromJson(canvasJson)
                )
            }
        }
        return out
    }

    private fun parsePhotoJson(json: String): WebPhoto? = runCatching {
        if (json.isBlank()) return@runCatching null
        val o = JSONObject(json)
        val url = o.optString("imageUrl")
        if (!url.startsWith("https://")) return@runCatching null
        WebPhoto(
            imageUrl = url,
            caption = o.optString("caption"),
            sourceDomain = o.optString("sourceDomain"),
            sourceUrl = o.optString("sourceUrl")
        )
    }.getOrNull()

    private fun parseSourcesJson(json: String): List<WebSource> = runCatching {
        val arr = JSONArray(json)
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    WebSource(
                        index = o.optInt("index", i + 1),
                        title = o.optString("title"),
                        url = o.optString("url"),
                        domain = o.optString("domain"),
                        snippet = o.optString("snippet"),
                        fullText = o.optString("snippet"),
                        provider = o.optString("provider", "Saved"),
                        imageUrl = o.optString("imageUrl").takeIf { it.startsWith("https://") }
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    fun insertTask(
        title: String,
        role: String,
        status: AgentTaskStatus,
        progress: Float = 0f,
        detail: String = ""
    ): Long {
        val cv = ContentValues().apply {
            put("title", title)
            put("role", role)
            put("status", status.name)
            put("progress", progress)
            put("detail", detail)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("swarm_tasks", null, cv)
    }

    fun updateTask(id: Long, status: AgentTaskStatus, progress: Float, detail: String? = null) {
        val cv = ContentValues().apply {
            put("status", status.name)
            put("progress", progress.coerceIn(0f, 1f))
            if (detail != null) put("detail", detail)
        }
        writableDatabase.update("swarm_tasks", cv, "id = ?", arrayOf(id.toString()))
    }

    fun listTasks(limit: Int = 20): List<AgentTaskRecord> {
        val out = mutableListOf<AgentTaskRecord>()
        readableDatabase.query("swarm_tasks", null, null, null, null, null, "id DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                val statusName = c.getString(c.getColumnIndexOrThrow("status"))
                out += AgentTaskRecord(
                    id = c.getLong(c.getColumnIndexOrThrow("id")),
                    title = c.getString(c.getColumnIndexOrThrow("title")),
                    role = c.getString(c.getColumnIndexOrThrow("role")),
                    status = runCatching { AgentTaskStatus.valueOf(statusName) }.getOrDefault(AgentTaskStatus.PENDING),
                    progress = c.getFloat(c.getColumnIndexOrThrow("progress")),
                    detail = c.getString(c.getColumnIndexOrThrow("detail")),
                    createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at"))
                )
            }
        }
        return out
    }

    fun addLearnedSkill(ruleText: String) {
        val clean = ruleText.trim()
        val cv = ContentValues().apply {
            put("rule_text", clean)
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insert("learned_skills", null, cv)
        // Mirror /learn into persistent user_memories as a pinned instruction
        saveMemory(clean, category = "instructions", isPinned = true, source = "chat")
    }

    fun listLearnedSkills(): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.query("learned_skills", arrayOf("rule_text"), null, null, null, null, "id ASC").use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        return out
    }

    fun cacheChunk(title: String, url: String, domain: String, body: String) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("source_title", title)
            put("source_url", url)
            put("domain", domain)
            put("body", body)
            put("created_at", System.currentTimeMillis())
        }
        val rowId = db.insert("knowledge_chunks", null, cv)
        if (rowId > 0) {
            runCatching {
                db.execSQL(
                    "INSERT INTO knowledge_fts(docid, source_title, body) VALUES (?, ?, ?)",
                    arrayOf(rowId, title, body)
                )
            }
        }
    }

    fun searchCachedChunks(query: String, limit: Int = 6): List<StoredChunk> {
        val tokens = query.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.take(6)
        if (tokens.isEmpty()) return emptyList()
        val ftsQuery = tokens.joinToString(" OR ") { "$it*" }
        val out = mutableListOf<StoredChunk>()
        runCatching {
            readableDatabase.rawQuery(
                """
                SELECT kc.id, kc.source_title, kc.source_url, kc.domain, kc.body
                FROM knowledge_fts f
                JOIN knowledge_chunks kc ON kc.id = f.docid
                WHERE knowledge_fts MATCH ?
                LIMIT ?
                """.trimIndent(),
                arrayOf(ftsQuery, limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out += StoredChunk(
                        id = c.getLong(0),
                        sourceTitle = c.getString(1),
                        sourceUrl = c.getString(2),
                        domain = c.getString(3),
                        body = c.getString(4)
                    )
                }
            }
        }
        if (out.isEmpty()) {
            val likeArg = "%${tokens.first()}%"
            runCatching {
                readableDatabase.rawQuery(
                    """
                    SELECT id, source_title, source_url, domain, body
                    FROM knowledge_chunks
                    WHERE lower(source_title) LIKE ? OR lower(body) LIKE ?
                    ORDER BY id DESC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(likeArg, likeArg, limit.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        out += StoredChunk(
                            id = c.getLong(0),
                            sourceTitle = c.getString(1),
                            sourceUrl = c.getString(2),
                            domain = c.getString(3),
                            body = c.getString(4)
                        )
                    }
                }
            }
        }
        return out
    }
}
