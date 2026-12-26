package com.callmind.ai.telecom

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.callmind.ai.backend.CallMindBackend

/** Handles non-UI call notification actions (Decline, Hang up) directly in the background. */
class CallNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val callId = intent.getStringExtra(CallNotificationManager.EXTRA_CALL_ID) ?: return
        CallMindBackend.initialize(context.applicationContext)
        when (intent.action) {
            CallNotificationManager.ACTION_DECLINE -> {
                CallMindBackend.rejectCall(callId)
                CallNotificationManager.cancel(context, callId)
            }
            CallNotificationManager.ACTION_HANGUP -> {
                CallMindBackend.hangupCall(callId)
            }
            CallNotificationManager.ACTION_ANSWER_MANUAL -> {
                CallMindBackend.answerManual(callId)
            }
            CallNotificationManager.ACTION_ANSWER_AI -> {
                CallMindBackend.answerWithAi(callId)
            }
            CallNotificationManager.ACTION_CALLBACK -> {
                val number = intent.getStringExtra(CallNotificationManager.EXTRA_NUMBER)?.trim().orEmpty()
                CallNotificationManager.cancelMissed(context, callId)
                if (number.isNotEmpty()) {
                    CallMindBackend.placeCall(number, useAi = false) { _, _, _ -> }
                }
            }
        }
    }
}
