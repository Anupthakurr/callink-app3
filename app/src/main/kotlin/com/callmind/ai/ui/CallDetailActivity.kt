package com.callmind.ai.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.callmind.ai.R
import com.callmind.ai.backend.CallMindBackend

class CallDetailActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CallMindBackend.initialize(this)
        setContentView(R.layout.activity_call_detail)
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val callId = intent.getStringExtra(EXTRA_CALL_ID) ?: return finish()
        val call = CallMindBackend.getCall(callId) ?: return finish()

        findViewById<Button>(R.id.backButton).setOnClickListener { finish() }
        findViewById<Button>(R.id.deleteButton).setOnClickListener {
            AlertDialog.Builder(this, R.style.Cm_Dialog)
                .setTitle("Delete call record?")
                .setMessage("Removes this call, transcript, and saved AI message from the phone database.")
                .setPositiveButton("Delete") { _, _ ->
                    CallMindBackend.deleteCall(callId)
                    finish()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        findViewById<TextView>(R.id.detailNumber).text = call.remoteNumber
        findViewById<TextView>(R.id.detailMeta).text = buildString {
            append(call.direction.replaceFirstChar { it.uppercase() })
            append(" · ").append(call.mode.uppercase())
            append(" · ").append(call.state)
            append("\n").append(call.createdAt)
            if (!call.disconnectCause.isNullOrBlank()) append(" · ").append(call.disconnectCause)
        }

        val promptView = findViewById<TextView>(R.id.detailPrompt)
        if (!call.prompt.isNullOrBlank()) {
            promptView.visibility = View.VISIBLE
            promptView.text = "AI Goal: ${call.prompt}"
        }

        val msg = CallMindBackend.getMessage(callId)
        val msgPanel = findViewById<View>(R.id.messagePanel)
        if (msg != null) {
            msgPanel.visibility = View.VISIBLE
            findViewById<TextView>(R.id.messageBody).text = buildString {
                if (!msg.outcome.isNullOrBlank()) append("Outcome: ").append(msg.outcome).append("\n")
                if (!msg.callerName.isNullOrBlank()) append("Person: ").append(msg.callerName).append("\n")
                if (!msg.reason.isNullOrBlank()) append(msg.reason).append("\n")
                if (!msg.callbackNumber.isNullOrBlank()) append("Callback: ").append(msg.callbackNumber).append("\n")
                append("Urgency: ").append(msg.urgency.uppercase())
            }.trim()
        }

        val transcriptContainer = findViewById<LinearLayout>(R.id.detailTranscript)
        TranscriptRenderer.render(
            this,
            transcriptContainer,
            CallMindBackend.getTranscript(callId),
            "No transcript captured for this call.",
        )

        val events = CallMindBackend.listEvents(callId)
        findViewById<TextView>(R.id.detailEvents).text = if (events.isEmpty()) {
            "No events recorded."
        } else {
            events.joinToString("\n") { "${it.at.take(19).replace('T', ' ')}  ${it.event}" }
        }
    }

    companion object {
        const val EXTRA_CALL_ID = "extra_call_id"
    }
}
