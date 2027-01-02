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
    DEGRADED("PARTIAL"),
    FAILED("FAILED"),
    CANCELLED("CANCELLED"),
    DENIED("DENIED")
}

data class VaultDocument(
    val id: Long,
    val title: String,
    val fileName: String,
    val mimeType: String,
    val sha256: String,
    val sizeBytes: Long,
    val pageCount: Int,
    val chunkCount: Int,
    val createdAtMs: Long,
    val updatedAtMs: Long
)

data class VaultChunk(
    val id: Long,
    val docId: Long,
    val docTitle: String,
    val chunkIndex: Int,
    val pageNumber: Int,
    val heading: String,
    val body: String,
    val embedding: FloatArray? = null
)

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
data class IndexedPhotoRecord(
    val mediaId: Long,
    val uri: String,
    val displayName: String,
    val bucket: String,
    val dateTaken: Long,
    val exifSummary: String,
    val labels: String,
    val ocrText: String
)

data class ToolSkillRecord(
    val id: Long,
    val userPattern: String,
    val toolName: String,
    val exampleCall: String,
    val successCount: Int
)

class BlueOceanDb(context: Context) : SQLiteOpenHelper(context, "blueocean.db", null, 9) {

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
        createPhotoIndexAndSkillTables(db)
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vault_documents (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                file_name TEXT NOT NULL,
                mime_type TEXT NOT NULL,
                content_sha256 TEXT NOT NULL UNIQUE,
                size_bytes INTEGER NOT NULL,
                page_count INTEGER NOT NULL DEFAULT 1,
                chunk_count INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vault_chunks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                doc_id INTEGER NOT NULL,
                chunk_index INTEGER NOT NULL,
                page_number INTEGER NOT NULL DEFAULT 1,
                heading TEXT NOT NULL DEFAULT '',
                body TEXT NOT NULL,
                token_count INTEGER NOT NULL DEFAULT 0,
                embedding_model TEXT NOT NULL DEFAULT '',
                embedding_dim INTEGER NOT NULL DEFAULT 0,
                embedding_blob BLOB,
                created_at INTEGER NOT NULL,
                FOREIGN KEY(doc_id) REFERENCES vault_documents(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_vault_chunks_doc ON vault_chunks(doc_id, chunk_index)")
        runCatching {
            db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS vault_chunks_fts USING fts4(heading, body)")
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_norm ON user_memories(normalized_content)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memory_consolidation_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                merged_from_ids TEXT NOT NULL,
                surviving_id INTEGER NOT NULL,
                reason TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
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
            if (oldVersion < 8) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vault_documents (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                file_name TEXT NOT NULL,
                mime_type TEXT NOT NULL,
                content_sha256 TEXT NOT NULL UNIQUE,
                size_bytes INTEGER NOT NULL,
                page_count INTEGER NOT NULL DEFAULT 1,
                chunk_count INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vault_chunks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                doc_id INTEGER NOT NULL,
                chunk_index INTEGER NOT NULL,
                page_number INTEGER NOT NULL DEFAULT 1,
                heading TEXT NOT NULL DEFAULT '',
                body TEXT NOT NULL,
                token_count INTEGER NOT NULL DEFAULT 0,
                embedding_model TEXT NOT NULL DEFAULT '',
                embedding_dim INTEGER NOT NULL DEFAULT 0,
                embedding_blob BLOB,
                created_at INTEGER NOT NULL,
                FOREIGN KEY(doc_id) REFERENCES vault_documents(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_vault_chunks_doc ON vault_chunks(doc_id, chunk_index)")
        runCatching {
            db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS vault_chunks_fts USING fts4(heading, body)")
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_norm ON user_memories(normalized_content)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memory_consolidation_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                merged_from_ids TEXT NOT NULL,
                surviving_id INTEGER NOT NULL,
                reason TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        }
        if (oldVersion < 9) {
            createPhotoIndexAndSkillTables(db)
        }
    }

    private fun createPhotoIndexAndSkillTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS photo_index (
                media_id INTEGER PRIMARY KEY,
                uri TEXT NOT NULL,
                display_name TEXT NOT NULL DEFAULT '',
                bucket TEXT NOT NULL DEFAULT '',
                date_taken INTEGER NOT NULL DEFAULT 0,
                exif_summary TEXT NOT NULL DEFAULT '',
                labels TEXT NOT NULL DEFAULT '',
                ocr_text TEXT NOT NULL DEFAULT '',
                indexed_at INTEGER NOT NULL
            );
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_photo_index_date ON photo_index(date_taken DESC);")
        runCatching {
            db.execSQL(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS photo_index_fts
                USING fts4(display_name, bucket, labels, ocr_text, exif_summary);
                """.trimIndent()
            )
        }
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tool_skills (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_pattern TEXT NOT NULL,
                tool_name TEXT NOT NULL,
                example_call TEXT NOT NULL,
                success_count INTEGER NOT NULL DEFAULT 1,
                updated_at INTEGER NOT NULL
            );
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tool_skills_tool ON tool_skills(tool_name);")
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

    fun getMemoryById(id: Long): UserMemory? {
        readableDatabase.rawQuery(
            "SELECT * FROM user_memories WHERE id = ? LIMIT 1",
            arrayOf(id.toString())
        ).use { c ->
            return if (c.moveToFirst()) cursorToMemory(c) else null
        }
    }

    fun findMemoryByNormalizedContent(normalizedContent: String): UserMemory? {
        readableDatabase.rawQuery(
            "SELECT * FROM user_memories WHERE normalized_content = ? LIMIT 1",
            arrayOf(normalizedContent)
        ).use { c ->
            return if (c.moveToFirst()) cursorToMemory(c) else null
        }
    }

    fun searchMemories(query: String, limit: Int = 50): List<UserMemory> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return listMemories(limit = limit)
        val tokens = trimmed.lowercase(java.util.Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
            .take(6)
        if (tokens.isEmpty()) return emptyList()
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
        findMemoryByNormalizedContent(norm)?.let { return MemorySaveOutcome.AlreadyExists(it) }

        val existing = listMemories(limit = 500)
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
        var id = -1L
        db.beginTransaction()
        try {
            id = db.insert("user_memories", null, cv)
            if (id <= 0L) return MemorySaveOutcome.Rejected("Database insert failed.")
            db.execSQL(
                "INSERT INTO user_memories_fts(docid, content, category) VALUES (?, ?, ?)",
                arrayOf(id, clean, cat)
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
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
        isPinned: Boolean? = null,
        allowLongImport: Boolean = false
    ): Boolean {
        val current = getMemoryById(id) ?: return false
        val clean = newContent?.let { MemoryManager.sanitizeContent(it) } ?: current.content
        if (newContent != null) {
            val rejection = MemoryManager.validateForSave(clean, allowLongImport = allowLongImport)
            if (rejection != null) return false
        } else if (clean.length < 4) {
            return false
        }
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
        var rows = 0
        db.beginTransaction()
        try {
            rows = db.update("user_memories", cv, "id = ?", arrayOf(id.toString()))
            if (rows > 0) {
                db.execSQL("DELETE FROM user_memories_fts WHERE docid = ?", arrayOf(id))
                db.execSQL(
                    "INSERT INTO user_memories_fts(docid, content, category) VALUES (?, ?, ?)",
                    arrayOf(id, clean, cat)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return rows > 0
    }

    fun deleteMemory(id: Long): Boolean {
        val db = writableDatabase
        var rows = 0
        db.beginTransaction()
        try {
            rows = db.delete("user_memories", "id = ?", arrayOf(id.toString()))
            db.execSQL("DELETE FROM user_memories_fts WHERE docid = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return rows > 0
    }

    fun clearAllMemories() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("user_memories", null, null)
            db.execSQL("DELETE FROM user_memories_fts;")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun consolidateDuplicateMemories(): Int {
        val all = listMemories(limit = 500)
        if (all.size < 2) return 0
        val deletedIds = mutableSetOf<Long>()
        var mergedCount = 0
        val now = System.currentTimeMillis()
        for (i in all.indices) {
            val keeper = all[i]
            if (keeper.id in deletedIds) continue
            for (j in (i + 1) until all.size) {
                val cand = all[j]
                if (cand.id in deletedIds) continue
                if (cand.category != keeper.category) continue
                val sim = MemoryManager.jaccardSimilarity(keeper.normalizedContent, cand.normalizedContent)
                if (keeper.normalizedContent == cand.normalizedContent || sim >= 0.78) {
                    if (deleteMemory(cand.id)) {
                        deletedIds += cand.id
                        mergedCount++
                        runCatching {
                            writableDatabase.execSQL(
                                "INSERT INTO memory_consolidation_log(merged_from_ids, surviving_id, reason, created_at) VALUES (?, ?, ?, ?)",
                                arrayOf(cand.id.toString(), keeper.id, "dedup_sim_${"%.2f".format(sim)}", now)
                            )
                        }
                    }
                }
            }
        }
        return mergedCount
    }

    fun upsertVaultDocument(
        title: String,
        fileName: String,
        mimeType: String,
        sha256: String,
        sizeBytes: Long,
        pageCount: Int,
        chunks: List<Triple<Int, String, String>>,
        embeddings: List<ByteArray?> = emptyList(),
        embeddingModel: String = "",
        embeddingDim: Int = 0
    ): Long {
        val now = System.currentTimeMillis()
        val db = writableDatabase
        db.beginTransaction()
        try {
            var existingId = -1L
            db.rawQuery("SELECT id FROM vault_documents WHERE content_sha256 = ? LIMIT 1", arrayOf(sha256)).use { c ->
                if (c.moveToFirst()) existingId = c.getLong(0)
            }
            if (existingId > 0L) {
                db.setTransactionSuccessful()
                return existingId
            }
            val cv = ContentValues().apply {
                put("title", title)
                put("file_name", fileName)
                put("mime_type", mimeType)
                put("content_sha256", sha256)
                put("size_bytes", sizeBytes)
                put("page_count", pageCount)
                put("chunk_count", chunks.size)
                put("created_at", now)
                put("updated_at", now)
            }
            val docId = db.insert("vault_documents", null, cv)
            if (docId <= 0L) return -1L
            chunks.forEachIndexed { idx, (pageNo, heading, body) ->
                val ccv = ContentValues().apply {
                    put("doc_id", docId)
                    put("chunk_index", idx)
                    put("page_number", pageNo)
                    put("heading", heading)
                    put("body", body)
                    put("token_count", (body.length / 4).coerceAtLeast(1))
                    put("embedding_model", embeddingModel)
                    put("embedding_dim", embeddingDim)
                    embeddings.getOrNull(idx)?.let { put("embedding_blob", it) }
                    put("created_at", now)
                }
                val chunkId = db.insert("vault_chunks", null, ccv)
                if (chunkId > 0L) {
                    db.execSQL(
                        "INSERT INTO vault_chunks_fts(docid, heading, body) VALUES (?, ?, ?)",
                        arrayOf(chunkId, heading, body)
                    )
                }
            }
            db.setTransactionSuccessful()
            return docId
        } finally {
            db.endTransaction()
        }
    }

    fun listVaultDocuments(limit: Int = 100): List<VaultDocument> {
        val out = mutableListOf<VaultDocument>()
        readableDatabase.rawQuery(
            "SELECT * FROM vault_documents ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += VaultDocument(
                    id = c.getLong(c.getColumnIndexOrThrow("id")),
                    title = c.getString(c.getColumnIndexOrThrow("title")),
                    fileName = c.getString(c.getColumnIndexOrThrow("file_name")),
                    mimeType = c.getString(c.getColumnIndexOrThrow("mime_type")),
                    sha256 = c.getString(c.getColumnIndexOrThrow("content_sha256")),
                    sizeBytes = c.getLong(c.getColumnIndexOrThrow("size_bytes")),
                    pageCount = c.getInt(c.getColumnIndexOrThrow("page_count")),
                    chunkCount = c.getInt(c.getColumnIndexOrThrow("chunk_count")),
                    createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at")),
                    updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at"))
                )
            }
        }
        return out
    }

    fun searchVaultChunks(query: String, limit: Int = 8): List<VaultChunk> {
        val tokens = query.trim().lowercase(java.util.Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
            .take(8)
        if (tokens.isEmpty()) return emptyList()
        val ftsQuery = tokens.joinToString(" OR ") { "$it*" }
        val out = mutableListOf<VaultChunk>()
        runCatching {
            readableDatabase.rawQuery(
                """
                SELECT vc.id, vc.doc_id, vd.title, vc.chunk_index, vc.page_number, vc.heading, vc.body, vc.embedding_blob, vc.embedding_dim
                FROM vault_chunks_fts f
                JOIN vault_chunks vc ON vc.id = f.docid
                JOIN vault_documents vd ON vd.id = vc.doc_id
                WHERE vault_chunks_fts MATCH ?
                LIMIT ?
                """.trimIndent(),
                arrayOf(ftsQuery, limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val blob = c.getBlob(7)
                    val dim = c.getInt(8)
                    val emb = if (blob != null && dim > 0) EmbeddingCodec.decodeInt8(blob, dim) else null
                    out += VaultChunk(
                        id = c.getLong(0),
                        docId = c.getLong(1),
                        docTitle = c.getString(2),
                        chunkIndex = c.getInt(3),
                        pageNumber = c.getInt(4),
                        heading = c.getString(5),
                        body = c.getString(6),
                        embedding = emb
                    )
                }
            }
        }
        return out
    }

    fun deleteVaultDocument(docId: Long): Boolean {
        val db = writableDatabase
        var rows = 0
        db.beginTransaction()
        try {
            db.rawQuery("SELECT id FROM vault_chunks WHERE doc_id = ?", arrayOf(docId.toString())).use { c ->
                while (c.moveToNext()) {
                    db.execSQL("DELETE FROM vault_chunks_fts WHERE docid = ?", arrayOf(c.getLong(0)))
                }
            }
            db.delete("vault_chunks", "doc_id = ?", arrayOf(docId.toString()))
            rows = db.delete("vault_documents", "id = ?", arrayOf(docId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return rows > 0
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

    // ---- Offline Photo Semantic & OCR Index ----

    fun getIndexedPhotoIds(limit: Int = 50_000): Set<Long> {
        val ids = HashSet<Long>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT media_id FROM photo_index ORDER BY date_taken DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) ids += c.getLong(0)
            }
        }
        return ids
    }

    fun upsertPhotoIndex(record: IndexedPhotoRecord) {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("media_id", record.mediaId)
            put("uri", record.uri)
            put("display_name", record.displayName)
            put("bucket", record.bucket)
            put("date_taken", record.dateTaken)
            put("exif_summary", record.exifSummary)
            put("labels", record.labels)
            put("ocr_text", record.ocrText)
            put("indexed_at", now)
        }
        runCatching {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.insertWithOnConflict("photo_index", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                runCatching {
                    db.execSQL("DELETE FROM photo_index_fts WHERE docid = ?", arrayOf(record.mediaId))
                    db.execSQL(
                        "INSERT INTO photo_index_fts(docid, display_name, bucket, labels, ocr_text, exif_summary) VALUES (?, ?, ?, ?, ?, ?)",
                        arrayOf(record.mediaId, record.displayName, record.bucket, record.labels, record.ocrText, record.exifSummary)
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun searchPhotoIndex(query: String, limit: Int = 6): List<IndexedPhotoRecord> {
        val tokens = query.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 }
            .distinct()
            .take(6)
        if (tokens.isEmpty()) return emptyList()
        val results = mutableListOf<IndexedPhotoRecord>()
        val seen = HashSet<Long>()
        val ftsQuery = tokens.joinToString(" OR ") { "${it}*" }
        runCatching {
            readableDatabase.rawQuery(
                """
                SELECT p.media_id, p.uri, p.display_name, p.bucket, p.date_taken, p.exif_summary, p.labels, p.ocr_text
                FROM photo_index p
                JOIN photo_index_fts f ON p.media_id = f.docid
                WHERE photo_index_fts MATCH ?
                ORDER BY p.date_taken DESC
                LIMIT ?
                """.trimIndent(),
                arrayOf(ftsQuery, limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val rec = IndexedPhotoRecord(
                        mediaId = c.getLong(0),
                        uri = c.getString(1),
                        displayName = c.getString(2),
                        bucket = c.getString(3),
                        dateTaken = c.getLong(4),
                        exifSummary = c.getString(5),
                        labels = c.getString(6),
                        ocrText = c.getString(7)
                    )
                    if (seen.add(rec.mediaId)) results += rec
                }
            }
        }
        if (results.size < limit) {
            val likeArg = "%${tokens.first()}%"
            runCatching {
                readableDatabase.rawQuery(
                    """
                    SELECT media_id, uri, display_name, bucket, date_taken, exif_summary, labels, ocr_text
                    FROM photo_index
                    WHERE lower(labels) LIKE ? OR lower(ocr_text) LIKE ? OR lower(display_name) LIKE ? OR lower(bucket) LIKE ? OR lower(exif_summary) LIKE ?
                    ORDER BY date_taken DESC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(likeArg, likeArg, likeArg, likeArg, likeArg, limit.toString())
                ).use { c ->
                    while (c.moveToNext() && results.size < limit) {
                        val id = c.getLong(0)
                        if (seen.add(id)) {
                            results += IndexedPhotoRecord(
                                mediaId = id,
                                uri = c.getString(1),
                                displayName = c.getString(2),
                                bucket = c.getString(3),
                                dateTaken = c.getLong(4),
                                exifSummary = c.getString(5),
                                labels = c.getString(6),
                                ocrText = c.getString(7)
                            )
                        }
                    }
                }
            }
        }
        return results
    }

    // ---- Nightly & Self-Correcting Tool Skills ----

    fun upsertToolSkill(userPattern: String, toolName: String, exampleCall: String) {
        val cleanPattern = userPattern.trim().take(180)
        val cleanTool = toolName.trim().take(64)
        val cleanCall = exampleCall.trim().take(280)
        if (cleanPattern.length < 4 || cleanTool.isBlank() || cleanCall.isBlank()) return
        val now = System.currentTimeMillis()
        runCatching {
            val existingId = readableDatabase.rawQuery(
                "SELECT id, success_count FROM tool_skills WHERE tool_name = ? AND lower(user_pattern) = ? LIMIT 1",
                arrayOf(cleanTool, cleanPattern.lowercase())
            ).use { c ->
                if (c.moveToFirst()) c.getLong(0) to c.getInt(1) else null
            }
            if (existingId != null) {
                val cv = ContentValues().apply {
                    put("example_call", cleanCall)
                    put("success_count", existingId.second + 1)
                    put("updated_at", now)
                }
                writableDatabase.update("tool_skills", cv, "id = ?", arrayOf(existingId.first.toString()))
            } else {
                val cv = ContentValues().apply {
                    put("user_pattern", cleanPattern)
                    put("tool_name", cleanTool)
                    put("example_call", cleanCall)
                    put("success_count", 1)
                    put("updated_at", now)
                }
                writableDatabase.insert("tool_skills", null, cv)
            }
        }
    }

    fun findRelevantToolSkills(query: String, limit: Int = 3): List<ToolSkillRecord> {
        val qTokens = query.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.toSet()
        if (qTokens.isEmpty()) return emptyList()
        val scored = mutableListOf<Pair<Int, ToolSkillRecord>>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT id, user_pattern, tool_name, example_call, success_count FROM tool_skills ORDER BY success_count DESC, updated_at DESC LIMIT 80",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val rec = ToolSkillRecord(
                        id = c.getLong(0),
                        userPattern = c.getString(1),
                        toolName = c.getString(2),
                        exampleCall = c.getString(3),
                        successCount = c.getInt(4)
                    )
                    val pTokens = rec.userPattern.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.toSet()
                    val overlap = qTokens.intersect(pTokens).size
                    if (overlap > 0) {
                        scored += (overlap * 10 + rec.successCount.coerceAtMost(5)) to rec
                    }
                }
            }
        }
        return scored.sortedByDescending { it.first }.take(limit).map { it.second }
    }
}
