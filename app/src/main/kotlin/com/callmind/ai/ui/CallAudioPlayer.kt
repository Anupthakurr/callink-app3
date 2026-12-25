package com.callmind.ai.ui

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.io.File

/** Single-instance WAV playback helper shared by the Logs Recordings section and Call Details. */
object CallAudioPlayer {
    data class PlaybackState(
        val callId: String?,
        val playing: Boolean,
        val positionMs: Int,
        val durationMs: Int,
        val error: String? = null,
    )

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var activeCallId: String? = null
    private var listener: ((PlaybackState) -> Unit)? = null

    private val ticker = object : Runnable {
        override fun run() {
            val mp = player ?: return
            if (mp.isPlaying) {
                emit(PlaybackState(activeCallId, true, mp.currentPosition, mp.duration.coerceAtLeast(0)))
                handler.postDelayed(this, 250L)
            }
        }
    }

    fun currentCallId(): String? = activeCallId

    fun isPlaying(callId: String): Boolean = activeCallId == callId && player?.isPlaying == true

    fun currentPositionMs(callId: String): Int =
        if (activeCallId == callId) runCatching { player?.currentPosition ?: 0 }.getOrDefault(0) else 0

    fun currentDurationMs(callId: String): Int =
        if (activeCallId == callId) runCatching { player?.duration ?: 0 }.getOrDefault(0) else 0

    fun setListener(cb: ((PlaybackState) -> Unit)?) {
        listener = cb
    }

    fun togglePlay(callId: String, filePath: String) {
        if (activeCallId == callId && player != null) {
            val mp = player!!
            if (mp.isPlaying) {
                mp.pause()
                handler.removeCallbacks(ticker)
                emit(PlaybackState(callId, false, mp.currentPosition, mp.duration.coerceAtLeast(0)))
            } else {
                mp.start()
                handler.removeCallbacks(ticker)
                handler.post(ticker)
            }
            return
        }

        stop()
        val file = File(filePath)
        if (!file.exists() || file.length() == 0L) {
            emit(PlaybackState(callId, false, 0, 0, error = "Recording file not found"))
            return
        }
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(filePath)
                setOnCompletionListener {
                    val dur = runCatching { it.duration }.getOrDefault(0)
                    handler.removeCallbacks(ticker)
                    emit(PlaybackState(callId, false, 0, dur))
                }
                prepare()
                start()
            }
            player = mp
            activeCallId = callId
            handler.post(ticker)
        } catch (e: Exception) {
            stop()
            emit(PlaybackState(callId, false, 0, 0, error = e.message ?: "Playback failed"))
        }
    }

    fun seekTo(callId: String, positionMs: Int) {
        if (activeCallId != callId) return
        val mp = player ?: return
        runCatching {
            mp.seekTo(positionMs.coerceIn(0, mp.duration.coerceAtLeast(0)))
            emit(PlaybackState(callId, mp.isPlaying, mp.currentPosition, mp.duration.coerceAtLeast(0)))
        }
    }

    fun stopIfPlaying(callId: String) {
        if (activeCallId == callId) stop()
    }

    fun stop() {
        handler.removeCallbacks(ticker)
        val endedId = activeCallId
        activeCallId = null
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        if (endedId != null) emit(PlaybackState(endedId, false, 0, 0))
    }

    private fun emit(state: PlaybackState) {
        listener?.invoke(state)
    }
}
