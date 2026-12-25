package com.callmind.ai.telecom

import android.content.Intent
import android.telecom.Call
import android.telecom.InCallService
import android.util.Log
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.ui.InCallActivity

/**
 * Default-dialer InCallService connected directly to the embedded [CallMindBackend] in-process.
 * No remote gateway server or network hop sits between Telecom and the AI agent.
 */
class CallMindInCallService : InCallService() {
    private val callbacks = mutableMapOf<Call, Call.Callback>()
    private val lastStateByCall = mutableMapOf<Call, Int>()

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        CallMindBackend.initialize(applicationContext)
        val (entry, pending) = CallRegistry.register(call)
        lastStateByCall[call] = CallRegistry.androidState(call)
        val callback = object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) {
                lastStateByCall[call] = state
                CallMindBackend.onCallStateChanged(entry.callId, call)
                CallNotificationManager.showOrUpdate(this@CallMindInCallService, entry.callId, call)
                CallRegistry.notifyChanged()
            }

            override fun onDetailsChanged(call: Call, details: Call.Details) {
                val state = CallRegistry.androidState(call)
                val previous = lastStateByCall.put(call, state)
                if (previous != state) {
                    CallMindBackend.onCallStateChanged(entry.callId, call)
                }
                CallNotificationManager.showOrUpdate(this@CallMindInCallService, entry.callId, call)
                CallRegistry.notifyChanged()
            }
        }
        callbacks[call] = callback
        call.registerCallback(callback)

        CallMindBackend.onCallAdded(entry.callId, call, pending)
        // Always post the high-priority CallStyle/fullScreenIntent notification first so
        // Android 14+ and OEM watchdogs see an active call UI even when background pop-ups are restricted.
        CallNotificationManager.showOrUpdate(this, entry.callId, call)
        showInCallUi(entry.callId)
    }

    override fun onCallRemoved(call: Call) {
        val callId = CallRegistry.callIdFor(call)
        lastStateByCall.remove(call)
        callbacks.remove(call)?.let { runCatching { call.unregisterCallback(it) } }
        if (callId != null) {
            CallNotificationManager.cancel(this, callId)
            CallMindBackend.onCallRemoved(callId, call)
        }
        CallRegistry.remove(call)
        super.onCallRemoved(call)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearAllTrackedCalls()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearAllTrackedCalls()
        super.onDestroy()
    }

    /**
     * Prevents zombie calls from staying in CallRegistry if Telecom unbinds this service
     * (e.g. during an OEM watchdog disconnect) without calling `onCallRemoved`.
     */
    private fun clearAllTrackedCalls() {
        callbacks.forEach { (call, cb) -> runCatching { call.unregisterCallback(cb) } }
        callbacks.clear()
        lastStateByCall.clear()
        CallRegistry.clearAll().forEach { entry ->
            CallNotificationManager.cancel(this, entry.callId)
            CallMindBackend.onCallRemoved(entry.callId, entry.call)
        }
    }

    private fun showInCallUi(callId: String) {
        runCatching {
            startActivity(
                Intent(this, InCallActivity::class.java)
                    .putExtra(CallNotificationManager.EXTRA_CALL_ID, callId)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                    ),
            )
        }.onFailure { err ->
            Log.w("CallMindInCallService", "direct InCallActivity launch blocked; fullScreenIntent active", err)
        }
    }
}
