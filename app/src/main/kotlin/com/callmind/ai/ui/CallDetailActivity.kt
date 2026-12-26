package com.callmind.ai.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.callmind.ai.R
import com.callmind.ai.audio.CallRecorder
import com.callmind.ai.backend.CallMindBackend
import java.io.File

class CallDetailActivity : Activity() {
    private var currentCallId: String? = null
    private var recordingDurationMs: Long = 0L
    private lateinit var playIcon: ImageView
    private lateinit var seekBar: SeekBar
    private lateinit var timeText: TextView

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        ThemeHelper.applyActivityOverride(this, newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CallMindBackend.initialize(this)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
        setContentView(R.layout.activity_call_detail)
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val callId = intent.getStringExtra(EXTRA_CALL_ID) ?: return finish()
        currentCallId = callId
        val call = CallMindBackend.getCall(callId) ?: return finish()

        findViewById<Button>(R.id.backButton).setOnClickListener { finish() }
        findViewById<Button>(R.id.deleteButton).setOnClickListener {
            AlertDialog.Builder(this, R.style.Cm_Dialog)
                .setTitle("Delete call record?")
                .setMessage("Removes this call, recording, transcript, and saved AI message from the phone database.")
                .setPositiveButton("Delete") { _, _ ->
                    CallAudioPlayer.stopIfPlaying(callId)
                    CallMindBackend.deleteCall(callId)
                    finish()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        findViewById<TextView>(R.id.detailNumber).text = call.remoteNumber
        findViewById<TextView>(R.id.detailMeta).text = buildString {
            append(call.direction.replaceFirstChar { it.uppercase() })
            val modeLabel = if (call.mode.equals("ai", ignoreCase = true)) "AI" else call.mode.replaceFirstChar { it.uppercase() }
            append(", ").append(modeLabel)
            append(", ").append(call.state)
            append("\n").append(call.createdAt)
            if (!call.disconnectCause.isNullOrBlank()) append(", ").append(call.disconnectCause)
        }

        val promptView = findViewById<TextView>(R.id.detailPrompt)
        if (!call.prompt.isNullOrBlank()) {
            promptView.visibility = View.VISIBLE
            promptView.text = "AI goal: ${call.prompt}"
        }

        // Inline call recording player
        val recordingPanel = findViewById<View>(R.id.recordingPanel)
        playIcon = findViewById(R.id.detailPlayIcon)
        seekBar = findViewById(R.id.detailSeekBar)
        timeText = findViewById(R.id.detailTimeText)
        val recPath = call.recordingPath
        if (!recPath.isNullOrBlank() && File(recPath).exists()) {
            val size = File(recPath).length()
            recordingDurationMs = call.recordingDurationMs
            recordingPanel.visibility = View.VISIBLE
            findViewById<TextView>(R.id.recordingMetaText).text =
                "${CallRecorder.formatDuration(recordingDurationMs)}, ${CallRecorder.formatSize(size)}"
            seekBar.max = recordingDurationMs.toInt().coerceAtLeast(1)
            timeText.text = "0:00 / ${CallRecorder.formatDuration(recordingDurationMs)}"
            findViewById<View>(R.id.detailPlayButton).setOnClickListener {
                CallAudioPlayer.togglePlay(callId, recPath)
            }
            seekBar.setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) CallAudioPlayer.seekTo(callId, progress)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                    override fun onStopTrackingTouch(sb: SeekBar?) = Unit
                },
            )
            findViewById<Button>(R.id.deleteRecordingButton).setOnClickListener {
                AlertDialog.Builder(this, R.style.Cm_Dialog)
                    .setTitle("Delete recording?")
                    .setMessage("Deletes the audio file for this call. Transcript remains saved.")
                    .setPositiveButton("Delete") { _, _ ->
                        CallAudioPlayer.stopIfPlaying(callId)
                        CallMindBackend.deleteRecording(callId)
                        recordingPanel.visibility = View.GONE
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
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
                append("Urgency: ").append(msg.urgency.replaceFirstChar { it.uppercase() })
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

    override fun onResume() {
        super.onResume()
        val id = currentCallId ?: return
        CallAudioPlayer.setListener { state ->
            runOnUiThread {
                if (state.error != null) {
                    Toast.makeText(this, state.error, Toast.LENGTH_SHORT).show()
                }
                if (state.callId == id) {
                    playIcon.setImageResource(if (state.playing) R.drawable.ic_pause else R.drawable.ic_play)
                    val totalMs = if (state.durationMs > 0) state.durationMs else recordingDurationMs.toInt()
                    seekBar.max = totalMs.coerceAtLeast(1)
                    seekBar.progress = state.positionMs.coerceIn(0, seekBar.max)
                    timeText.text = "${CallRecorder.formatDuration(state.positionMs.toLong())} / ${CallRecorder.formatDuration(totalMs.toLong())}"
                }
            }
        }
    }

    override fun onPause() {
        CallAudioPlayer.setListener(null)
        CallAudioPlayer.stop()
        super.onPause()
    }

    companion object {
        const val EXTRA_CALL_ID = "extra_call_id"
    }
}
