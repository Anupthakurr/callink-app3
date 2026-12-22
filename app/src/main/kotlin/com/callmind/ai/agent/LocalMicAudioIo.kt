package com.callmind.ai.agent

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import com.callmind.ai.audio.MediaStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Local mic + speaker audio loop used for the "Test AI (No SIM call)" feature so users can
 * verify their Gemini Live API key, voice, and prompt before placing a real carrier call.
 */
class LocalMicAudioIo(
    private val context: Context,
    private val onMicFrame: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) : GeminiLiveCallAgent.AudioSink {
    private val playbackQueue = LinkedBlockingQueue<ByteArray>()
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var audioManager: AudioManager? = null
    private var prevMode: Int = AudioManager.MODE_NORMAL
    private var prevSpeaker: Boolean = false

    @Volatile
    private var running = false
    private val threads = mutableListOf<Thread>()

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        return try {
            val am = context.getSystemService(AudioManager::class.java)
            audioManager = am
            prevMode = am.mode
            @Suppress("DEPRECATION")
            prevSpeaker = am.isSpeakerphoneOn
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true

            val minRec = AudioRecord.getMinBufferSize(
                MediaStream.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val rec = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(pcmFormat(AudioFormat.CHANNEL_IN_MONO))
                .setBufferSizeInBytes(maxOf(minRec, MediaStream.FRAME_BYTES) * 4)
                .build()
            check(rec.state == AudioRecord.STATE_INITIALIZED) {
                rec.release()
                "Microphone could not be initialized"
            }
            if (AcousticEchoCanceler.isAvailable()) {
                aec = runCatching {
                    AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            }

            val minTrk = AudioTrack.getMinBufferSize(
                MediaStream.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val trk = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(pcmFormat(AudioFormat.CHANNEL_OUT_MONO))
                .setBufferSizeInBytes(maxOf(minTrk, MediaStream.FRAME_BYTES * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            record = rec
            track = trk
            running = true
            rec.startRecording()
            trk.play()

            threads += Thread({ captureLoop(rec) }, "test-mic-capture").apply { start() }
            threads += Thread({ playbackLoop(trk) }, "test-spk-play").apply { start() }
            true
        } catch (e: Exception) {
            Log.e(TAG, "local audio start failed", e)
            stop()
            onError(e.message ?: "Audio failed")
            false
        }
    }

    override fun sendAudio(pcm16kFrame: ByteArray) {
        if (running) playbackQueue.offer(pcm16kFrame)
    }

    override fun clearPlayback() {
        playbackQueue.clear()
        runCatching {
            track?.pause()
            track?.flush()
            track?.play()
        }
    }

    fun stop() {
        running = false
        playbackQueue.clear()
        threads.forEach(Thread::interrupt)
        runCatching { record?.stop() }
        runCatching { track?.stop() }
        threads.forEach { runCatching { it.join(400) } }
        threads.clear()
        runCatching { aec?.release() }
        aec = null
        runCatching { record?.release() }
        runCatching { track?.release() }
        record = null
        track = null
        audioManager?.let { am ->
            runCatching {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = prevSpeaker
                am.mode = prevMode
            }
        }
    }

    private fun captureLoop(rec: AudioRecord) {
        val frame = ByteArray(MediaStream.FRAME_BYTES)
        while (running) {
            var read = 0
            while (read < frame.size && running) {
                val n = rec.read(frame, read, frame.size - read)
                if (n <= 0) return
                read += n
            }
            if (running) onMicFrame(frame.copyOf(read))
        }
    }

    private fun playbackLoop(trk: AudioTrack) {
        while (running) {
            val chunk = try {
                playbackQueue.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return
            } ?: continue
            trk.write(chunk, 0, chunk.size)
        }
    }

    private fun pcmFormat(channelMask: Int): AudioFormat = AudioFormat.Builder()
        .setSampleRate(MediaStream.SAMPLE_RATE)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setChannelMask(channelMask)
        .build()

    private companion object {
        const val TAG = "LocalMicAudioIo"
    }
}
