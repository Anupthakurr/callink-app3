package com.callmind.ai.telecom

import android.os.Build
import android.telecom.Call
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

object CallRegistry {
    data class Entry(val callId: String, val call: Call)

    data class PendingOutgoing(
        val callId: String,
        val number: String,
        val useAi: Boolean,
        val prompt: String?,
        val voice: String?,
    )

    fun interface Listener {
        fun onCallsChanged()
    }

    private val callsById = LinkedHashMap<String, Call>()
    private val idsByCall = IdentityHashMap<Call, String>()
    private val pendingOutgoing = ArrayDeque<PendingOutgoing>()
    private val rejectedCallIds = mutableSetOf<String>()
    private val listeners = CopyOnWriteArraySet<Listener>()

    @Synchronized
    fun reserveOutgoing(
        callId: String,
        number: String,
        useAi: Boolean,
        prompt: String?,
        voice: String?,
    ) {
        pendingOutgoing.removeAll { it.callId == callId }
        pendingOutgoing.addLast(PendingOutgoing(callId, normalize(number), useAi, prompt, voice))
    }

    @Synchronized
    fun cancelOutgoingReservation(callId: String) {
        pendingOutgoing.removeAll { it.callId == callId }
    }

    /** Returns (Entry, claimed PendingOutgoing if this was an app-initiated outgoing call). */
    @Synchronized
    fun register(call: Call): Pair<Entry, PendingOutgoing?> {
        pruneDeadLocked()
        idsByCall[call]?.let { return Entry(it, call) to null }

        val number = normalize(call.details.handle?.schemeSpecificPart.orEmpty())
        val direction = call.details.callDirection
        val reserved = if (direction == Call.Details.DIRECTION_OUTGOING) {
            claimOutgoing(number)
        } else {
            null
        }
        val callId = reserved?.callId ?: "call_${UUID.randomUUID()}"

        callsById[callId] = call
        idsByCall[call] = callId
        notifyListeners()
        return Entry(callId, call) to reserved
    }

    @Synchronized
    fun remove(call: Call): String? {
        val callId = idsByCall.remove(call) ?: return null
        callsById.remove(callId)
        rejectedCallIds.remove(callId)
        notifyListeners()
        return callId
    }

    @Synchronized
    fun removeById(callId: String): Call? {
        val call = callsById.remove(callId) ?: return null
        idsByCall.remove(call)
        rejectedCallIds.remove(callId)
        notifyListeners()
        return call
    }

    /** Clears all tracked calls (e.g. when InCallService is unbound by Telecom). */
    @Synchronized
    fun clearAll(): List<Entry> {
        if (callsById.isEmpty()) return emptyList()
        val removed = callsById.map { Entry(it.key, it.value) }
        callsById.clear()
        idsByCall.clear()
        rejectedCallIds.clear()
        notifyListeners()
        return removed
    }

    @Synchronized
    fun markRejected(callId: String) {
        rejectedCallIds.add(callId)
    }

    @Synchronized
    fun clearRejected(callId: String) {
        rejectedCallIds.remove(callId)
    }

    @Synchronized
    fun wasRejected(callId: String): Boolean = rejectedCallIds.contains(callId)

    @Synchronized
    fun callIdFor(call: Call): String? = idsByCall[call]

    @Synchronized
    fun get(callId: String): Call? = callsById[callId]

    @Synchronized
    fun snapshot(): List<Entry> = callsById.map { Entry(it.key, it.value) }

    /**
     * Always prefers live (non-disconnected) calls, newest first, so a stale zombie call
     * whose `onCallRemoved` was missed can never intercept UI buttons like End Call.
     */
    @Synchronized
    fun primaryCall(preferredCallId: String? = null): Entry? {
        pruneDeadLocked()
        if (callsById.isEmpty()) return null
        if (!preferredCallId.isNullOrBlank()) {
            val preferred = callsById[preferredCallId]
            if (preferred != null && isLiveState(androidState(preferred))) {
                return Entry(preferredCallId, preferred)
            }
        }
        val entries = callsById.entries.toList()
        val states = entries.map { androidState(it.value) }
        val idx = selectPrimaryIndex(states)
        return if (idx >= 0) Entry(entries[idx].key, entries[idx].value) else null
    }

    /** Pure helper: picks newest active/live call index, falling back to newest entry. */
    internal fun selectPrimaryIndex(states: List<Int>): Int {
        if (states.isEmpty()) return -1
        for (i in states.lastIndex downTo 0) {
            if (isLiveState(states[i])) return i
        }
        return states.lastIndex
    }

    private fun isLiveState(state: Int): Boolean =
        state != Call.STATE_DISCONNECTED && state != Call.STATE_DISCONNECTING

    private fun pruneDeadLocked() {
        val dead = callsById.entries.filter { (_, call) ->
            val st = androidState(call)
            st == Call.STATE_DISCONNECTED
        }.map { it.key }
        if (dead.isNotEmpty()) {
            dead.forEach { id ->
                // Remove from callsById so UI buttons never target a zombie call,
                // but keep idsByCall intact until onCallRemoved() calls remove(call)
                // so disconnectCause, missed-call alerts, and Sales queue callbacks fire.
                callsById.remove(id)
            }
        }
    }

    fun stateWireName(call: Call): String = CallStateMapper.fromAndroidState(androidState(call)).wireName

    fun androidState(call: Call): Int = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            call.details.state
        } else {
            @Suppress("DEPRECATION")
            call.state
        }
    }.getOrDefault(Call.STATE_DISCONNECTED)

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun notifyChanged() = notifyListeners()

    private fun claimOutgoing(number: String): PendingOutgoing? {
        if (pendingOutgoing.isEmpty()) return null
        val match = pendingOutgoing.firstOrNull { numbersEquivalent(it.number, number) }
            ?: pendingOutgoing.firstOrNull()
            ?: return null
        pendingOutgoing.remove(match)
        return match
    }

    private fun notifyListeners() {
        listeners.forEach { it.onCallsChanged() }
    }

    private fun normalize(value: String): String = value.filter { it.isDigit() || it == '+' }

    private fun numbersEquivalent(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val aDigits = a.filter(Char::isDigit)
        val bDigits = b.filter(Char::isDigit)
        return aDigits == bDigits || aDigits.takeLast(10) == bDigits.takeLast(10)
    }
}
