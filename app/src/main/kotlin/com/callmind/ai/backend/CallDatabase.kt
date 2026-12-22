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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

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
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getString(idx)
    }

    private companion object {
        const val DB_NAME = "callmind.db"
        const val DB_VERSION = 1
    }
}
