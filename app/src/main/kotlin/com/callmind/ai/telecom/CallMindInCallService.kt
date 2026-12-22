package com.callmind.ai.telecom

import android.content.Intent
import android.telecom.Call
import android.telecom.InCallService
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.ui.InCallActivity

/**
 * Default-dialer InCallService connected directly to the embedded [CallMindBackend] in-process.
 * No remote gateway server or network hop sits between Telecom and the AI agent.
 */
class CallMindInCallService : InCallService() {
    private val callbacks = mutableMapOf<Call, Call.Callback>()

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        CallMindBackend.initialize(applicationContext)
        val (entry, pending) = CallRegistry.register(call)
        val callback = object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) {
                CallMindBackend.onCallStateChanged(entry.callId, call)
                CallRegistry.notifyChanged()
            }

            override fun onDetailsChanged(call: Call, details: Call.Details) {
                CallMindBackend.onCallStateChanged(entry.callId, call)
                CallRegistry.notifyChanged()
            }
        }
        callbacks[call] = callback
        call.registerCallback(callback)

        CallMindBackend.onCallAdded(entry.callId, call, pending)
        showInCallUi()
    }

    override fun onCallRemoved(call: Call) {
        val callId = CallRegistry.callIdFor(call)
        callbacks.remove(call)?.let(call::unregisterCallback)
        if (callId != null) {
            CallMindBackend.onCallRemoved(callId, call)
        }
        CallRegistry.remove(call)
        super.onCallRemoved(call)
    }

    private fun showInCallUi() {
        startActivity(
            Intent(this, InCallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }
}
