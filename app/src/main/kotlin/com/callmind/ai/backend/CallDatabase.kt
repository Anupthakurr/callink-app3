package com.callmind.ai.backend

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.time.Instant

/**
 * Embedded SQLite database living inside the Android app (`callmind.db`).
 * Persists calls, events, transcripts, and AI-captured messages/summaries with zero cloud backend.
 */
class CallDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE calls (
                id TEXT PRIMARY KEY,
                remote_number TEXT NOT NULL,
                direction TEXT NOT NULL,
                state TEXT NOT NULL,
                mode TEXT NOT NULL,
                prompt TEXT,
                voice TEXT,
                summary TEXT,
                disconnect_cause TEXT,
                recording_path TEXT,
                recording_duration_ms INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                answered_at TEXT,
                ended_at TEXT
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_calls_created ON calls (created_at DESC)")
        db.execSQL(
            """
            CREATE TABLE call_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                call_id TEXT NOT NULL,
                event TEXT NOT NULL,
                payload TEXT NOT NULL,
                at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_events_call ON call_events (call_id, id)")
        db.execSQL(
            """
            CREATE TABLE transcripts (
                call_id TEXT PRIMARY KEY,
                lines TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE messages (
                call_id TEXT PRIMARY KEY,
                remote_number TEXT NOT NULL,
                direction TEXT NOT NULL,
                caller_name TEXT,
                reason TEXT,
                callback_number TEXT,
                urgency TEXT NOT NULL,
                outcome TEXT,
                taken_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_messages_taken ON messages (taken_at DESC)")
        createKnowledgeTable(db)
        createSalesTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            runCatching { db.execSQL("ALTER TABLE calls ADD COLUMN recording_path TEXT") }
            runCatching { db.execSQL("ALTER TABLE calls ADD COLUMN recording_duration_ms INTEGER NOT NULL DEFAULT 0") }
        }
        if (oldVersion < 3) {
            createKnowledgeTable(db)
        }
        if (oldVersion < 4) {
            createSalesTables(db)
        }
    }

    private fun createSalesTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sales_leads (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL DEFAULT '',
                number TEXT NOT NULL,
                match_key TEXT NOT NULL,
                note TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'pending',
                call_id TEXT,
                summary TEXT,
                attempts INTEGER NOT NULL DEFAULT 0,
                position INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sales_leads_pos ON sales_leads (position ASC, created_at ASC)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sales_scheme_docs (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                mime_type TEXT,
                ext TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                content TEXT NOT NULL,
                char_count INTEGER NOT NULL,
                token_count INTEGER NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun createKnowledgeTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS knowledge_docs (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                mime_type TEXT,
                ext TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                content TEXT NOT NULL,
                char_count INTEGER NOT NULL,
                token_count INTEGER NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_knowledge_created ON knowledge_docs (created_at DESC)")
    }

    @Synchronized
    fun upsertCall(record: CallRecord) {
        val values = ContentValues().apply {
            put("id", record.id)
            put("remote_number", record.remoteNumber)
            put("direction", record.direction)
            put("state", record.state)
            put("mode", record.mode)
            put("prompt", record.prompt)
            put("voice", record.voice)
            put("summary", record.summary)
            put("disconnect_cause", record.disconnectCause)
            put("recording_path", record.recordingPath)
            put("recording_duration_ms", record.recordingDurationMs)
            put("created_at", record.createdAt)
            put("updated_at", record.updatedAt)
            put("answered_at", record.answeredAt)
            put("ended_at", record.endedAt)
        }
        writableDatabase.insertWithOnConflict("calls", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun getCall(callId: String): CallRecord? {
        readableDatabase.rawQuery("SELECT * FROM calls WHERE id = ? LIMIT 1", arrayOf(callId)).use { c ->
            return if (c.moveToFirst()) c.toCallRecord() else null
        }
    }

    @Synchronized
    fun listCalls(limit: Int = 100, modeFilter: String? = null): List<CallRecord> {
        val sql = if (modeFilter != null) {
            "SELECT * FROM calls WHERE mode = ? ORDER BY created_at DESC LIMIT ?"
        } else {
            "SELECT * FROM calls ORDER BY created_at DESC LIMIT ?"
        }
        val args = if (modeFilter != null) {
            arrayOf(modeFilter, limit.coerceIn(1, 500).toString())
        } else {
            arrayOf(limit.coerceIn(1, 500).toString())
        }
        readableDatabase.rawQuery(sql, args).use { c ->
            val out = mutableListOf<CallRecord>()
            while (c.moveToNext()) out += c.toCallRecord()
            return out
        }
    }

    @Synchronized
    fun updateCallState(
        callId: String,
        state: String,
        mode: String? = null,
        disconnectCause: String? = null,
        answeredAt: String? = null,
        endedAt: String? = null,
    ) {
        val existing = getCall(callId) ?: return
        upsertCall(
            existing.copy(
                state = state,
                mode = mode ?: existing.mode,
                disconnectCause = disconnectCause ?: existing.disconnectCause,
                answeredAt = existing.answeredAt ?: answeredAt,
                endedAt = endedAt ?: existing.endedAt,
                updatedAt = Instant.now().toString(),
            ),
        )
    }

    @Synchronized
    fun updateCallMode(callId: String, mode: String, prompt: String? = null) {
        val existing = getCall(callId) ?: return
        upsertCall(
            existing.copy(
                mode = mode,
                prompt = prompt ?: existing.prompt,
                updatedAt = Instant.now().toString(),
            ),
        )
    }

    @Synchronized
    fun updateCallSummary(callId: String, summary: String) {
        val existing = getCall(callId) ?: return
        upsertCall(existing.copy(summary = summary, updatedAt = Instant.now().toString()))
    }

    @Synchronized
    fun updateCallRecording(callId: String, path: String?, durationMs: Long) {
        val existing = getCall(callId) ?: return
        upsertCall(
            existing.copy(
                recordingPath = path,
                recordingDurationMs = durationMs,
                updatedAt = Instant.now().toString(),
            ),
        )
    }

    @Synchronized
    fun listRecordedCalls(limit: Int = 200): List<CallRecord> {
        readableDatabase.rawQuery(
            "SELECT * FROM calls WHERE recording_path IS NOT NULL AND recording_path != '' ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 500).toString()),
        ).use { c ->
            val out = mutableListOf<CallRecord>()
            while (c.moveToNext()) out += c.toCallRecord()
            return out
        }
    }

    @Synchronized
    fun addEvent(callId: String, event: String, payload: Map<String, String> = emptyMap()) {
        val json = JSONObject().apply { payload.forEach { (k, v) -> put(k, v) } }.toString()
        val values = ContentValues().apply {
            put("call_id", callId)
            put("event", event)
            put("payload", json)
            put("at", Instant.now().toString())
        }
        writableDatabase.insert("call_events", null, values)
    }

    @Synchronized
    fun listEvents(callId: String): List<CallEventRecord> {
        readableDatabase.rawQuery(
            "SELECT id, call_id, event, payload, at FROM call_events WHERE call_id = ? ORDER BY id ASC",
            arrayOf(callId),
        ).use { c ->
            val out = mutableListOf<CallEventRecord>()
            while (c.moveToNext()) {
                out += CallEventRecord(
                    id = c.getLong(0),
                    callId = c.getString(1),
                    event = c.getString(2),
                    payload = c.getString(3),
                    at = c.getString(4),
                )
            }
            return out
        }
    }

    @Synchronized
    fun saveTranscript(callId: String, lines: List<TranscriptLine>) {
        if (lines.isEmpty()) return
        val values = ContentValues().apply {
            put("call_id", callId)
            put("lines", TranscriptLine.listToJson(lines).toString())
            put("updated_at", Instant.now().toString())
        }
        writableDatabase.insertWithOnConflict("transcripts", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun getTranscript(callId: String): List<TranscriptLine> {
        readableDatabase.rawQuery(
            "SELECT lines FROM transcripts WHERE call_id = ? LIMIT 1",
            arrayOf(callId),
        ).use { c ->
            return if (c.moveToFirst()) TranscriptLine.listFromJson(c.getString(0)) else emptyList()
        }
    }

    @Synchronized
    fun saveMessage(message: SavedMessage) {
        val values = ContentValues().apply {
            put("call_id", message.callId)
            put("remote_number", message.remoteNumber)
            put("direction", message.direction)
            put("caller_name", message.callerName)
            put("reason", message.reason)
            put("callback_number", message.callbackNumber)
            put("urgency", message.urgency)
            put("outcome", message.outcome)
            put("taken_at", message.takenAt)
        }
        writableDatabase.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        val preview = buildString {
            if (!message.callerName.isNullOrBlank()) append(message.callerName).append(": ")
            if (!message.reason.isNullOrBlank()) append(message.reason)
            else if (!message.outcome.isNullOrBlank()) append(message.outcome)
        }.trim()
        if (preview.isNotEmpty()) updateCallSummary(message.callId, preview)
    }

    @Synchronized
    fun getMessage(callId: String): SavedMessage? {
        readableDatabase.rawQuery("SELECT * FROM messages WHERE call_id = ? LIMIT 1", arrayOf(callId)).use { c ->
            return if (c.moveToFirst()) c.toSavedMessage() else null
        }
    }

    @Synchronized
    fun listMessages(limit: Int = 100): List<SavedMessage> {
        readableDatabase.rawQuery(
            "SELECT * FROM messages ORDER BY taken_at DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 500).toString()),
        ).use { c ->
            val out = mutableListOf<SavedMessage>()
            while (c.moveToNext()) out += c.toSavedMessage()
            return out
        }
    }

    @Synchronized
    fun deleteCall(callId: String) {
        val db = writableDatabase
        db.delete("call_events", "call_id = ?", arrayOf(callId))
        db.delete("transcripts", "call_id = ?", arrayOf(callId))
        db.delete("messages", "call_id = ?", arrayOf(callId))
        db.delete("calls", "id = ?", arrayOf(callId))
    }

    @Synchronized
    fun upsertKnowledgeDoc(doc: KnowledgeDoc) {
        val values = ContentValues().apply {
            put("id", doc.id)
            put("name", doc.name)
            put("mime_type", doc.mimeType)
            put("ext", doc.ext)
            put("size_bytes", doc.sizeBytes)
            put("content", doc.content)
            put("char_count", doc.charCount)
            put("token_count", doc.tokenCount)
            put("enabled", if (doc.enabled) 1 else 0)
            put("created_at", doc.createdAt)
        }
        writableDatabase.insertWithOnConflict("knowledge_docs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun listKnowledgeDocs(includeContent: Boolean = false): List<KnowledgeDoc> {
        val cols = if (includeContent) {
            "id, name, mime_type, ext, size_bytes, content, char_count, token_count, enabled, created_at"
        } else {
            "id, name, mime_type, ext, size_bytes, '' AS content, char_count, token_count, enabled, created_at"
        }
        readableDatabase.rawQuery(
            "SELECT $cols FROM knowledge_docs ORDER BY created_at DESC",
            null,
        ).use { c ->
            val out = mutableListOf<KnowledgeDoc>()
            while (c.moveToNext()) out += c.toKnowledgeDoc()
            return out
        }
    }

    @Synchronized
    fun getKnowledgeDoc(docId: String): KnowledgeDoc? {
        readableDatabase.rawQuery(
            "SELECT id, name, mime_type, ext, size_bytes, content, char_count, token_count, enabled, created_at FROM knowledge_docs WHERE id = ? LIMIT 1",
            arrayOf(docId),
        ).use { c ->
            return if (c.moveToFirst()) c.toKnowledgeDoc() else null
        }
    }

    @Synchronized
    fun setKnowledgeDocEnabled(docId: String, enabled: Boolean): Boolean {
        val values = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        return writableDatabase.update("knowledge_docs", values, "id = ?", arrayOf(docId)) > 0
    }

    @Synchronized
    fun deleteKnowledgeDoc(docId: String): Boolean =
        writableDatabase.delete("knowledge_docs", "id = ?", arrayOf(docId)) > 0

    // ---- Sales Leads & Scheme Docs ----

    @Synchronized
    fun listSalesLeads(): List<com.callmind.ai.sales.SalesLead> {
        readableDatabase.rawQuery(
            "SELECT * FROM sales_leads ORDER BY position ASC, created_at ASC",
            null,
        ).use { c ->
            val out = mutableListOf<com.callmind.ai.sales.SalesLead>()
            while (c.moveToNext()) out += c.toSalesLead()
            return out
        }
    }

    @Synchronized
    fun getSalesLead(leadId: String): com.callmind.ai.sales.SalesLead? {
        readableDatabase.rawQuery("SELECT * FROM sales_leads WHERE id = ? LIMIT 1", arrayOf(leadId)).use { c ->
            return if (c.moveToFirst()) c.toSalesLead() else null
        }
    }

    @Synchronized
    fun insertSalesLeads(leads: List<com.callmind.ai.sales.SalesLead>) {
        if (leads.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (lead in leads) {
                val values = ContentValues().apply {
                    put("id", lead.id)
                    put("name", lead.name)
                    put("number", lead.number)
                    put("match_key", lead.matchKey)
                    put("note", lead.note)
                    put("status", lead.status)
                    put("call_id", lead.callId)
                    put("summary", lead.summary)
                    put("attempts", lead.attempts)
                    put("position", lead.position)
                    put("created_at", lead.createdAt)
                    put("updated_at", lead.updatedAt)
                }
                db.insertWithOnConflict("sales_leads", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun updateSalesLead(
        leadId: String,
        status: String,
        callId: String? = null,
        summary: String? = null,
        incrementAttempts: Boolean = false,
    ) {
        val cur = getSalesLead(leadId) ?: return
        val values = ContentValues().apply {
            put("status", status)
            put("call_id", callId ?: cur.callId)
            put("summary", summary ?: cur.summary)
            put("attempts", if (incrementAttempts) cur.attempts + 1 else cur.attempts)
            put("updated_at", Instant.now().toString())
        }
        writableDatabase.update("sales_leads", values, "id = ?", arrayOf(leadId))
    }

    @Synchronized
    fun deleteSalesLead(leadId: String): Boolean =
        writableDatabase.delete("sales_leads", "id = ?", arrayOf(leadId)) > 0

    @Synchronized
    fun clearSalesLeads() {
        writableDatabase.delete("sales_leads", null, null)
    }

    @Synchronized
    fun nextSalesLeadPosition(): Int {
        readableDatabase.rawQuery("SELECT COALESCE(MAX(position), -1) + 1 FROM sales_leads", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    @Synchronized
    fun upsertSalesSchemeDoc(doc: KnowledgeDoc) {
        val values = ContentValues().apply {
            put("id", doc.id)
            put("name", doc.name)
            put("mime_type", doc.mimeType)
            put("ext", doc.ext)
            put("size_bytes", doc.sizeBytes)
            put("content", doc.content)
            put("char_count", doc.charCount)
            put("token_count", doc.tokenCount)
            put("enabled", if (doc.enabled) 1 else 0)
            put("created_at", doc.createdAt)
        }
        writableDatabase.insertWithOnConflict("sales_scheme_docs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun listSalesSchemeDocs(includeContent: Boolean = false): List<KnowledgeDoc> {
        val cols = if (includeContent) {
            "id, name, mime_type, ext, size_bytes, content, char_count, token_count, enabled, created_at"
        } else {
            "id, name, mime_type, ext, size_bytes, '' AS content, char_count, token_count, enabled, created_at"
        }
        readableDatabase.rawQuery(
            "SELECT $cols FROM sales_scheme_docs ORDER BY created_at DESC",
            null,
        ).use { c ->
            val out = mutableListOf<KnowledgeDoc>()
            while (c.moveToNext()) out += c.toKnowledgeDoc()
            return out
        }
    }

    @Synchronized
    fun deleteSalesSchemeDoc(docId: String): Boolean =
        writableDatabase.delete("sales_scheme_docs", "id = ?", arrayOf(docId)) > 0

    @Synchronized
    fun clearSalesSchemeDocs() {
        writableDatabase.delete("sales_scheme_docs", null, null)
    }

    private fun Cursor.toSalesLead(): com.callmind.ai.sales.SalesLead = com.callmind.ai.sales.SalesLead(
        id = getString(getColumnIndexOrThrow("id")),
        name = getStringOrNull("name").orEmpty(),
        number = getString(getColumnIndexOrThrow("number")),
        matchKey = getString(getColumnIndexOrThrow("match_key")),
        note = getStringOrNull("note").orEmpty(),
        status = getString(getColumnIndexOrThrow("status")),
        callId = getStringOrNull("call_id"),
        summary = getStringOrNull("summary"),
        attempts = getLongOrDefault("attempts").toInt(),
        position = getLongOrDefault("position").toInt(),
        createdAt = getString(getColumnIndexOrThrow("created_at")),
        updatedAt = getString(getColumnIndexOrThrow("updated_at")),
    )

    private fun Cursor.toKnowledgeDoc(): KnowledgeDoc = KnowledgeDoc(
        id = getString(getColumnIndexOrThrow("id")),
        name = getString(getColumnIndexOrThrow("name")),
        mimeType = getStringOrNull("mime_type"),
        ext = getString(getColumnIndexOrThrow("ext")),
        sizeBytes = getLongOrDefault("size_bytes"),
        content = getStringOrNull("content").orEmpty(),
        charCount = getLongOrDefault("char_count").toInt(),
        tokenCount = getLongOrDefault("token_count").toInt(),
        enabled = getLongOrDefault("enabled", 1L) != 0L,
        createdAt = getString(getColumnIndexOrThrow("created_at")),
    )

    private fun Cursor.toCallRecord(): CallRecord = CallRecord(
        id = getString(getColumnIndexOrThrow("id")),
        remoteNumber = getString(getColumnIndexOrThrow("remote_number")),
        direction = getString(getColumnIndexOrThrow("direction")),
        state = getString(getColumnIndexOrThrow("state")),
        mode = getString(getColumnIndexOrThrow("mode")),
        prompt = getStringOrNull("prompt"),
        voice = getStringOrNull("voice"),
        summary = getStringOrNull("summary"),
        disconnectCause = getStringOrNull("disconnect_cause"),
        recordingPath = getStringOrNull("recording_path"),
        recordingDurationMs = getLongOrDefault("recording_duration_ms"),
        createdAt = getString(getColumnIndexOrThrow("created_at")),
        updatedAt = getString(getColumnIndexOrThrow("updated_at")),
        answeredAt = getStringOrNull("answered_at"),
        endedAt = getStringOrNull("ended_at"),
    )

    private fun Cursor.toSavedMessage(): SavedMessage = SavedMessage(
        callId = getString(getColumnIndexOrThrow("call_id")),
        remoteNumber = getString(getColumnIndexOrThrow("remote_number")),
        direction = getString(getColumnIndexOrThrow("direction")),
        callerName = getStringOrNull("caller_name"),
        reason = getStringOrNull("reason"),
        callbackNumber = getStringOrNull("callback_number"),
        urgency = getString(getColumnIndexOrThrow("urgency")),
        outcome = getStringOrNull("outcome"),
        takenAt = getString(getColumnIndexOrThrow("taken_at")),
    )

    private fun Cursor.getStringOrNull(col: String): String? {
        val idx = getColumnIndex(col)
        return if (idx < 0 || isNull(idx)) null else getString(idx)
    }

    private fun Cursor.getLongOrDefault(col: String, fallback: Long = 0L): Long {
        val idx = getColumnIndex(col)
        return if (idx < 0 || isNull(idx)) fallback else getLong(idx)
    }

    private companion object {
        const val DB_NAME = "callmind.db"
        const val DB_VERSION = 4
    }
}
