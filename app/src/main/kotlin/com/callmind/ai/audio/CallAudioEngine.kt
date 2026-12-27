package com.callmind.ai.audio

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Runs inside the shell-UID process (CAPTURE_AUDIO_OUTPUT + MODIFY_PHONE_STATE).
 * Captures VOICE_DOWNLINK (remote caller voice) and injects AI voice directly into the
 * TELEPHONY output device (call uplink), exchanging 16 kHz mono PCM frames over loopback
 * WebSocket with the embedded backend inside GoCall.AI.
 */
class CallAudioEngine(
    private val context: Context?,
    private val onLog: (String) -> Unit = {},
) {
    data class Target(
        val callId: String,
        val mediaUrl: String,
        val token: String,
        val mediaProviderAuthority: String? = null,
    )

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()
    private var session: Session? = null

    @Synchronized
    fun start(target: Target) {
        if (session?.target?.callId == target.callId) return
        stop()
        session = Session(target).also(Session::start)
    }

    @Synchronized
    fun stop(callId: String? = null) {
        val current = session ?: return
        if (callId != null && current.target.callId != callId) return
        current.close()
        session = null
    }

    @Synchronized
    fun activeCallId(): String? = session?.target?.callId

    private inner class Session(val target: Target) : WebSocketListener() {
        private var record: AudioRecord? = null
        private var track: AudioTrack? = null
        private val playbackQueue = LinkedBlockingQueue<ByteArray>()

        @Volatile
        private var running = true

        @Volatile
        private var socket: WebSocket? = null

        @Volatile
        private var localConn: LocalMediaChannel.Connection? = null
        private val threads = mutableListOf<Thread>()

        private fun logInfo(msg: String) {
            Log.i(TAG, msg)
            onLog(msg)
        }

        private fun logWarn(msg: String, t: Throwable? = null) {
            if (t != null) Log.w(TAG, msg, t) else Log.w(TAG, msg)
            onLog(if (t != null) "WARN $msg: ${t.message ?: t.javaClass.simpleName}" else "WARN $msg")
        }

        fun start() {
            if (!tryOpenBinderPipe()) {
                connect()
            }
            try {
                val rec = buildRecord()
                val trk = buildTrack()
                record = rec
                track = trk
                rec.startRecording()
                trk.play()
                val routeType = runCatching { trk.routedDevice?.type }.getOrNull()
                val transport = if (localConn != null) "binder_fd" else "ws"
                logInfo("audio started for ${target.callId}; routedDevice.type=$routeType transport=$transport")
                sendControl(MediaStream.statusMessage("live", "routed_type=$routeType,transport=$transport"))
                if (localConn != null) {
                    threads += thread("pipe-reader", ::localReadLoop)
                }
                threads += thread("capture", ::captureLoop)
                threads += thread("playback", ::playbackLoop)
            } catch (e: Throwable) {
                val msg = e.message ?: e.toString()
                Log.e(TAG, "audio init failed for ${target.callId}: $msg", e)
                onLog("ERROR audio init failed for ${target.callId}: $msg")
                sendControl(MediaStream.errorMessage(msg))
                releaseAudio()
                throw e
            }
        }

        fun close() {
            running = false
            val uds = localConn
            localConn = null
            uds?.close()
            val ws = socket
            socket = null
            runCatching { ws?.close(1000, "call_ended") }
            threads.forEach(Thread::interrupt)
            runCatching { record?.stop() }
            runCatching { track?.stop() }
            threads.forEach { it.join(500) }
            threads.clear()
            runCatching { ws?.cancel() }
            releaseAudio()
            logInfo("audio stopped for ${target.callId}")
        }

        private fun tryOpenBinderPipe(): Boolean {
            val authority = target.mediaProviderAuthority ?: run {
                logWarn("no mediaProviderAuthority for ${target.callId}; falling back to WebSocket")
                return false
            }
            return try {
                val pfd = fetchMediaPipeFd(authority, target.callId, target.token)
                if (pfd == null) {
                    logWarn("MediaPipeProvider $authority returned null fd; falling back to WebSocket")
                    return false
                }
                localConn = LocalMediaChannel.fromParcelFileDescriptor(pfd)
                logInfo("opened Binder socketpair pipe via $authority for ${target.callId}")
                true
            } catch (e: Throwable) {
                logWarn("MediaPipeProvider $authority failed; falling back to WebSocket", e)
                false
            }
        }

        private fun fetchMediaPipeFd(authority: String, callId: String, token: String): ParcelFileDescriptor? {
            val extras = Bundle().apply { putString(MediaPipeProvider.EXTRA_TOKEN, token) }
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
            val holderToken: IBinder = Binder()
            val getProvider = am.javaClass.getMethod(
                "getContentProviderExternal",
                String::class.java,
                Int::class.javaPrimitiveType,
                IBinder::class.java,
                String::class.java,
            )
            val holder = getProvider.invoke(am, authority, 0, holderToken, "gocall_audio")
                ?: error("getContentProviderExternal returned null")
            try {
                val provider = holder.javaClass.getField("provider").get(holder)
                    ?: error("ContentProviderHolder.provider is null")
                val reply = invokeProviderCall(provider, authority, callId, extras)
                    ?: error("provider.call returned null Bundle")
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    reply.getParcelable(MediaPipeProvider.EXTRA_FD, ParcelFileDescriptor::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    reply.getParcelable(MediaPipeProvider.EXTRA_FD)
                }
            } finally {
                runCatching {
                    am.javaClass.getMethod("removeContentProviderExternal", String::class.java, IBinder::class.java)
                        .invoke(am, authority, holderToken)
                }.onFailure {
                    runCatching {
                        am.javaClass.getMethod(
                            "removeContentProviderExternalAsUser",
                            String::class.java,
                            IBinder::class.java,
                            Int::class.javaPrimitiveType,
                        ).invoke(am, authority, holderToken, 0)
                    }
                }
            }
        }

        private fun invokeProviderCall(
            provider: Any,
            authority: String,
            callId: String,
            extras: Bundle,
        ): Bundle? {
            val cls = provider.javaClass
            val method = MediaPipeProvider.METHOD_OPEN_MEDIA_CHANNEL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val attribution = AttributionSource.Builder(Process.SHELL_UID)
                    .setPackageName("com.android.shell")
                    .build()
                val m = cls.getMethod(
                    "call",
                    AttributionSource::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Bundle::class.java,
                )
                return m.invoke(provider, attribution, authority, method, callId, extras) as? Bundle
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val m = cls.getMethod(
                    "call",
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Bundle::class.java,
                )
                return m.invoke(provider, "com.android.shell", null, authority, method, callId, extras) as? Bundle
            }
            val m = cls.getMethod(
                "call",
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                Bundle::class.java,
            )
            return m.invoke(provider, "com.android.shell", authority, method, callId, extras) as? Bundle
        }

        private fun sendControl(json: String) {
            val uds = localConn
            if (uds != null) {
                uds.sendControl(json)
            } else {
                socket?.send(json)
            }
        }

        private fun localReadLoop() {
            val conn = localConn ?: return
            while (running) {
                val (type, bytes) = conn.readFrame() ?: break
                when (type) {
                    LocalMediaChannel.TYPE_AGENT_PCM -> if (running) playbackQueue.offer(bytes)
                    LocalMediaChannel.TYPE_CONTROL_JSON -> handleControlText(bytes.toString(Charsets.UTF_8))
                }
            }
        }

        private fun handleControlText(text: String) {
            if (!MediaStream.isClearMessage(text)) return
            playbackQueue.clear()
            runCatching {
                track?.pause()
                track?.flush()
                track?.play()
            }
        }

        private fun releaseAudio() {
            runCatching { record?.release() }
            runCatching { track?.release() }
            record = null
            track = null
        }

        private fun connect() {
            if (!running) return
            val request = Request.Builder()
                .url(target.mediaUrl)
                .header("X-Device-Token", target.token)
                .build()
            socket = client.newWebSocket(request, this)
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (record != null && track != null) {
                webSocket.send(MediaStream.statusMessage("live", "transport=ws"))
            }
        }

        /** Shell audio -> embedded backend: remote caller voice in 20 ms PCM frames. */
        private fun captureLoop() {
            val rec = record ?: return
            val frame = ByteArray(MediaStream.FRAME_BYTES)
            var frames = 0L
            var nonZero = 0L
            var maxAmp = 0
            while (running) {
                var read = 0
                while (read < frame.size && running) {
                    val n = rec.read(frame, read, frame.size - read)
                    if (n <= 0) {
                        if (running) {
                            Log.w(TAG, "captureLoop read returned $n for ${target.callId}")
                            sendControl(MediaStream.errorMessage("AudioRecord.read returned $n"))
                        }
                        return
                    }
                    read += n
                }
                frames++
                var peak = 0
                var i = 0
                while (i + 1 < read) {
                    val sample = (frame[i].toInt() and 0xFF) or (frame[i + 1].toInt() shl 8)
                    val amp = kotlin.math.abs(sample.toShort().toInt())
                    if (amp > peak) peak = amp
                    i += 2
                }
                if (peak > 0) nonZero++
                if (peak > maxAmp) maxAmp = peak
                if (frames == 1L || frames == 50L || frames == 100L || frames == 250L || frames % 500L == 0L) {
                    logInfo("captureLoop ${target.callId} frame=$frames nonZero=$nonZero maxAmp=$maxAmp")
                }
                val uds = localConn
                if (uds != null) {
                    if (!uds.sendFrame(LocalMediaChannel.TYPE_CALLER_PCM, if (read == frame.size) frame else frame.copyOf(read))) {
                        logWarn("captureLoop pipe send failed for ${target.callId}")
                        return
                    }
                } else {
                    socket?.send(frame.toByteString(0, read))
                }
            }
            logInfo("captureLoop exit ${target.callId}: frames=$frames nonZero=$nonZero maxAmp=$maxAmp")
        }

        private fun playbackLoop() {
            val trk = track ?: return
            var txFrames = 0L
            while (running) {
                val chunk = try {
                    playbackQueue.poll(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    return
                } ?: continue
                val written = trk.write(chunk, 0, chunk.size)
                if (written < 0) {
                    logWarn("playbackLoop write returned $written for ${target.callId}")
                } else if (++txFrames == 1L || txFrames == 100L) {
                    logInfo("playbackLoop ${target.callId} txFrames=$txFrames lastWritten=$written")
                }
            }
        }

        /** Embedded backend -> shell audio: AI voice PCM queued for call uplink injection. */
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (running) playbackQueue.offer(bytes.toByteArray())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleControlText(text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!running || socket !== webSocket) return
            Log.w(TAG, "media socket failed for ${target.callId} (http ${response?.code})", t)
            retry(webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (running && socket === webSocket) retry(webSocket)
        }

        private fun retry(failed: WebSocket) {
            if (!running || socket !== failed) return
            socket = null
            Thread {
                Thread.sleep(600)
                if (running) connect()
            }.start()
        }

        private fun thread(name: String, body: () -> Unit) =
            Thread({ runCatching(body).onFailure { Log.w(TAG, "$name loop ended", it) } }, "callmind-$name")
                .apply { start() }

        @SuppressLint("MissingPermission")
        private fun buildRecord(): AudioRecord {
            val minBuf = AudioRecord.getMinBufferSize(
                MediaStream.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val builder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                .setAudioFormat(pcmFormat(AudioFormat.CHANNEL_IN_MONO))
                .setBufferSizeInBytes(maxOf(minBuf, MediaStream.FRAME_BYTES) * 4)
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setContext(context)
            val rec = builder.build()
            check(rec.state == AudioRecord.STATE_INITIALIZED) {
                rec.release()
                "VOICE_DOWNLINK capture unavailable on this device"
            }
            return rec
        }

        private fun buildTrack(): AudioTrack {
            val minBuf = AudioTrack.getMinBufferSize(
                MediaStream.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(pcmFormat(AudioFormat.CHANNEL_OUT_MONO))
                .setBufferSizeInBytes(maxOf(minBuf, MediaStream.FRAME_BYTES * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                builder.setContext(context)
            }
            val trk = builder.build()
            val telephony = telephonyOutput() ?: run {
                trk.release()
                throw IllegalStateException("TELEPHONY output device not found on this device")
            }
            trk.setPreferredDevice(telephony)
            return trk
        }
    }

    private companion object {
        const val TAG = "CallAudioEngine"

        fun pcmFormat(channelMask: Int): AudioFormat = AudioFormat.Builder()
            .setSampleRate(MediaStream.SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(channelMask)
            .build()

        fun telephonyOutput(): AudioDeviceInfo? {
            val getDevices = AudioManager::class.java
                .getDeclaredMethod("getDevicesStatic", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val devices = getDevices.invoke(null, AudioManager.GET_DEVICES_OUTPUTS) as Array<AudioDeviceInfo>
            return devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
        }
    }
}
