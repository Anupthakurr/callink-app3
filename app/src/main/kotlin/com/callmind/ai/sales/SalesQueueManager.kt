package com.callmind.ai.sales

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.backend.KnowledgeDoc
import com.callmind.ai.backend.KnowledgeExtractor
import com.callmind.ai.backend.PromptBuilder
import com.callmind.ai.telecom.SpamClassifier
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Sequential on-device AI sales dialer queue.
 * Places one outbound AI call at a time using the campaign's uploaded scheme document(s),
 * waits for each call to end, records the AI-captured outcome, respects opt-outs and
 * Spam-marked numbers, counts down a configurable delay, and dials the next pending lead.
 */
object SalesQueueManager {
    private const val PREFS_NAME = "gocall_sales"
    private const val KEY_PITCH = "pitch_goal"
    private const val KEY_DELAY_SEC = "delay_sec"
    private const val KEY_SKIP_SPAM = "skip_spam"
    private const val KEY_INCLUDE_GLOBAL_KB = "include_global_kb"

    const val DEFAULT_DELAY_SEC = 10
    const val MIN_DELAY_SEC = 5
    const val MAX_DELAY_SEC = 120

    interface Listener {
        fun onSalesQueueChanged(snapshot: SalesQueueSnapshot)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var queueState: String = SalesQueueSnapshot.STATE_IDLE

    @Volatile
    private var currentLeadId: String? = null

    @Volatile
    private var activeCallId: String? = null

    @Volatile
    private var pauseRequested: Boolean = false

    @Volatile
    private var nextCallInSec: Int = 0

    @Volatile
    private var lastMessage: String? = null

    private val countdownTicker = object : Runnable {
        override fun run() {
            if (queueState != SalesQueueSnapshot.STATE_WAITING) return
            if (pauseRequested) {
                queueState = SalesQueueSnapshot.STATE_PAUSED
                nextCallInSec = 0
                emit()
                return
            }
            if (nextCallInSec <= 1) {
                nextCallInSec = 0
                dialNextLead()
            } else {
                nextCallInSec--
                emit()
                handler.postDelayed(this, 1_000L)
            }
        }
    }

    fun initialize(context: Context) {
        appContext = context.applicationContext
        CallMindBackend.onSalesCallFinished = { callId, wasAnswered, causeLabel, outcome, summary ->
            handler.post { handleCallFinished(callId, wasAnswered, causeLabel, outcome, summary) }
        }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onSalesQueueChanged(snapshot())
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    // ---- Campaign settings ----

    fun pitchGoal(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PITCH, "")
            .orEmpty()

    fun setPitchGoal(context: Context, pitch: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PITCH, pitch.trim())
            .apply()
    }

    fun delaySec(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_DELAY_SEC, DEFAULT_DELAY_SEC)
            .coerceIn(MIN_DELAY_SEC, MAX_DELAY_SEC)

    fun setDelaySec(context: Context, sec: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_DELAY_SEC, sec.coerceIn(MIN_DELAY_SEC, MAX_DELAY_SEC))
            .apply()
    }

    fun skipSpam(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SKIP_SPAM, true)

    fun setSkipSpam(context: Context, skip: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SKIP_SPAM, skip)
            .apply()
    }

    fun includeGlobalKb(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_INCLUDE_GLOBAL_KB, false)

    fun setIncludeGlobalKb(context: Context, include: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_INCLUDE_GLOBAL_KB, include)
            .apply()
    }

    // ---- Leads & docs helpers ----

    fun addParsedLeads(leads: List<LeadImporter.ParsedLead>): Int {
        if (leads.isEmpty()) return 0
        var pos = CallMindBackend.nextSalesLeadPosition()
        val now = Instant.now().toString()
        val records = leads.map { lead ->
            SalesLead(
                id = "lead_${UUID.randomUUID().toString().take(12)}",
                name = lead.name,
                number = lead.number,
                matchKey = lead.matchKey,
                note = lead.note,
                status = SalesLead.STATUS_PENDING,
                position = pos++,
                createdAt = now,
                updatedAt = now,
            )
        }
        CallMindBackend.insertSalesLeads(records)
        if (queueState == SalesQueueSnapshot.STATE_DONE) {
            queueState = SalesQueueSnapshot.STATE_IDLE
        }
        emit()
        return records.size
    }

    fun existingMatchKeys(): Set<String> =
        CallMindBackend.listSalesLeads().map { it.matchKey }.toSet()

    fun deleteLead(leadId: String) {
        if (currentLeadId == leadId && queueState == SalesQueueSnapshot.STATE_RUNNING) return
        CallMindBackend.deleteSalesLead(leadId)
        emit()
    }

    fun clearQueue() {
        stop()
        CallMindBackend.clearSalesLeads()
        queueState = SalesQueueSnapshot.STATE_IDLE
        lastMessage = null
        emit()
    }

    fun retryRetryableLeads(): Int {
        val leads = CallMindBackend.listSalesLeads()
        var reset = 0
        for (lead in leads) {
            if (SalesLead.isRetryable(lead.status)) {
                CallMindBackend.updateSalesLead(lead.id, SalesLead.STATUS_PENDING)
                reset++
            }
        }
        if (reset > 0 && queueState == SalesQueueSnapshot.STATE_DONE) {
            queueState = SalesQueueSnapshot.STATE_IDLE
        }
        lastMessage = if (reset > 0) "Re-queued $reset leads." else "No retryable leads."
        emit()
        return reset
    }

    fun addSchemeDocument(fileName: String, bytes: ByteArray, mimeType: String? = null): KnowledgeDoc {
        val doc = CallMindBackend.addSalesSchemeDocument(fileName, bytes, mimeType)
        emit()
        return doc
    }

    fun deleteSchemeDocument(docId: String) {
        CallMindBackend.deleteSalesSchemeDoc(docId)
        emit()
    }

    // ---- Queue controls ----

    fun start(context: Context): String? {
        appContext = context.applicationContext
        if (queueState == SalesQueueSnapshot.STATE_RUNNING) return "Queue is already running."
        if (!CallMindBackend.settings().geminiConfigured) return "Add your Gemini API key in Config first."
        if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            return "CALL_PHONE permission is required."
        }
        if (CallMindBackend.listSalesLeads().none { it.status == SalesLead.STATUS_PENDING }) {
            return "Add at least one pending phone number first."
        }
        pauseRequested = false
        lastMessage = null
        handler.removeCallbacks(countdownTicker)
        dialNextLead()
        return null
    }

    fun pause() {
        pauseRequested = true
        if (queueState == SalesQueueSnapshot.STATE_WAITING) {
            handler.removeCallbacks(countdownTicker)
            nextCallInSec = 0
            queueState = SalesQueueSnapshot.STATE_PAUSED
            lastMessage = "Queue paused."
            emit()
        } else if (queueState == SalesQueueSnapshot.STATE_RUNNING) {
            lastMessage = "Pausing after current call finishes."
            emit()
        }
    }

    fun stop() {
        pauseRequested = true
        handler.removeCallbacks(countdownTicker)
        nextCallInSec = 0
        val callId = activeCallId
        if (callId != null) {
            CallMindBackend.hangupCall(callId) {}
        }
        val leadId = currentLeadId
        if (leadId != null) {
            CallMindBackend.updateSalesLead(leadId, SalesLead.STATUS_SKIPPED, summary = "Stopped by user")
        }
        activeCallId = null
        currentLeadId = null
        queueState = SalesQueueSnapshot.STATE_PAUSED
        lastMessage = "Queue stopped."
        emit()
    }

    fun skipCurrent() {
        if (queueState == SalesQueueSnapshot.STATE_WAITING) {
            handler.removeCallbacks(countdownTicker)
            nextCallInSec = 0
            dialNextLead()
            return
        }
        val callId = activeCallId
        if (callId != null) {
            lastMessage = "Skipping current call..."
            emit()
            CallMindBackend.hangupCall(callId) {}
        }
    }

    fun dialNextNow() {
        if (queueState == SalesQueueSnapshot.STATE_WAITING) {
            handler.removeCallbacks(countdownTicker)
            nextCallInSec = 0
            pauseRequested = false
            dialNextLead()
        }
    }

    fun snapshot(): SalesQueueSnapshot {
        val leads = CallMindBackend.listSalesLeads()
        val cur = currentLeadId?.let { id -> leads.firstOrNull { it.id == id } }
        return SalesQueueSnapshot(
            state = queueState,
            currentLeadId = currentLeadId,
            currentLeadLabel = cur?.displayTitle,
            nextCallInSec = nextCallInSec,
            lastMessage = lastMessage,
            leads = leads,
        )
    }

    private fun dialNextLead() {
        val ctx = appContext ?: return
        if (pauseRequested) {
            queueState = SalesQueueSnapshot.STATE_PAUSED
            emit()
            return
        }
        val spamSet = if (skipSpam(ctx)) SpamClassifier.getBlockedSet(ctx) else emptySet()
        val next = nextEligibleLead(CallMindBackend.listSalesLeads(), spamSet) { spamLead ->
            CallMindBackend.updateSalesLead(
                spamLead.id,
                SalesLead.STATUS_SKIPPED,
                summary = "Skipped (marked spam)",
            )
        }
        if (next == null) {
            currentLeadId = null
            activeCallId = null
            queueState = SalesQueueSnapshot.STATE_DONE
            lastMessage = "Queue finished."
            emit()
            return
        }

        val settings = CallMindBackend.settings()
        val schemeText = CallMindBackend.salesSchemeContext(includeGlobalKb = includeGlobalKb(ctx))
        val pitchGoal = pitchGoal(ctx)
        val systemPrompt = PromptBuilder.salesPrompt(
            ownerName = settings.ownerName,
            pitchGoal = pitchGoal,
            leadName = next.name,
            leadNote = next.note,
            schemeKnowledge = schemeText,
            defaultLanguage = settings.defaultLanguage,
        )

        currentLeadId = next.id
        queueState = SalesQueueSnapshot.STATE_RUNNING
        lastMessage = "Calling ${next.displayTitle}..."
        CallMindBackend.updateSalesLead(next.id, SalesLead.STATUS_CALLING, incrementAttempts = true)
        emit()

        CallMindBackend.placeCall(
            number = next.number,
            useAi = true,
            prompt = pitchGoal.ifBlank { "Sales scheme pitch: ${next.displayTitle}" },
            systemPromptOverride = systemPrompt,
        ) { ok, callId, err ->
            handler.post {
                if (ok && callId != null) {
                    activeCallId = callId
                    CallMindBackend.updateSalesLead(next.id, SalesLead.STATUS_CALLING, callId = callId)
                    emit()
                } else {
                    CallMindBackend.updateSalesLead(
                        next.id,
                        SalesLead.STATUS_FAILED,
                        summary = err ?: "Could not place call",
                    )
                    currentLeadId = null
                    activeCallId = null
                    scheduleNextOrPause()
                }
            }
        }
    }

    private fun handleCallFinished(
        callId: String,
        wasAnswered: Boolean,
        causeLabel: String,
        outcome: String?,
        summary: String?,
    ) {
        val active = activeCallId ?: return
        if (callId != active) return
        val leadId = currentLeadId ?: return

        val finalStatus = mapOutcomeToLeadStatus(wasAnswered, causeLabel, outcome)
        val finalSummary = summary?.takeIf { it.isNotBlank() } ?: when (finalStatus) {
            SalesLead.STATUS_NO_ANSWER -> "No answer ($causeLabel)"
            SalesLead.STATUS_FAILED -> "Call failed ($causeLabel)"
            SalesLead.STATUS_VOICEMAIL -> "Reached voicemail"
            SalesLead.STATUS_DO_NOT_CALL -> "Asked not to be called again"
            else -> null
        }
        CallMindBackend.updateSalesLead(leadId, finalStatus, callId = callId, summary = finalSummary)
        activeCallId = null
        currentLeadId = null
        scheduleNextOrPause()
    }

    private fun scheduleNextOrPause() {
        val ctx = appContext ?: return
        val remaining = CallMindBackend.listSalesLeads().any { it.status == SalesLead.STATUS_PENDING }
        if (!remaining) {
            queueState = SalesQueueSnapshot.STATE_DONE
            nextCallInSec = 0
            lastMessage = "Queue finished."
            emit()
            return
        }
        if (pauseRequested) {
            queueState = SalesQueueSnapshot.STATE_PAUSED
            nextCallInSec = 0
            lastMessage = "Queue paused."
            emit()
            return
        }
        val wait = delaySec(ctx)
        nextCallInSec = wait
        queueState = SalesQueueSnapshot.STATE_WAITING
        lastMessage = "Next call in ${wait}s"
        emit()
        handler.removeCallbacks(countdownTicker)
        handler.postDelayed(countdownTicker, 1_000L)
    }

    private fun emit() {
        val snap = snapshot()
        handler.post { listeners.forEach { it.onSalesQueueChanged(snap) } }
    }

    /** Pure helper: finds the first pending non-spam lead, skipping spam-marked entries if enabled. */
    internal fun nextEligibleLead(
        leads: List<SalesLead>,
        blockedKeys: Set<String>,
        onSkippedSpam: (SalesLead) -> Unit = {},
    ): SalesLead? {
        for (lead in leads) {
            if (lead.status != SalesLead.STATUS_PENDING) continue
            if (blockedKeys.isNotEmpty() && SpamClassifier.isSpam(lead.number, blockedKeys)) {
                onSkippedSpam(lead)
                continue
            }
            return lead
        }
        return null
    }

    /** Pure helper: maps call outcome and Telecom disconnect state to a clean sales lead status. */
    internal fun mapOutcomeToLeadStatus(
        wasAnswered: Boolean,
        causeLabel: String,
        rawOutcome: String?,
    ): String {
        val outcome = rawOutcome.orEmpty().trim().lowercase()
        return when {
            outcome.contains("do_not_call") || outcome.contains("dnc") || outcome.contains("opt_out") -> SalesLead.STATUS_DO_NOT_CALL
            outcome.contains("not_interested") || outcome.contains("declined") -> SalesLead.STATUS_NOT_INTERESTED
            outcome.contains("callback") -> SalesLead.STATUS_CALLBACK
            outcome.contains("interested") || outcome.contains("confirmed") || outcome.contains("booked") -> SalesLead.STATUS_INTERESTED
            outcome.contains("voicemail") -> SalesLead.STATUS_VOICEMAIL
            causeLabel == "error" -> SalesLead.STATUS_FAILED
            !wasAnswered -> SalesLead.STATUS_NO_ANSWER
            else -> SalesLead.STATUS_COMPLETED
        }
    }
}
