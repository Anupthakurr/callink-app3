package com.callmind.ai.backend

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.callmind.ai.R
import com.callmind.ai.ui.MainActivity

/**
 * Keeps the embedded SQLite/HTTP/WebSocket backend and AI call orchestrator alive
 * in the background so incoming calls can be answered by AI even when the screen is off.
 */
class LocalBackendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        CallMindBackend.initialize(applicationContext)
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "GoCall.AI embedded backend", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Keeps the local call backend and AI auto-answer ready."
                setShowBadge(false)
            },
        )
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val s = CallMindBackend.settings()
        val text = buildString {
            append(if (s.autoAnswer && s.geminiConfigured) "AI auto-answer ON" else "Embedded backend running")
            CallMindBackend.restServerEndpoint()?.let { append(" · ").append(it.removePrefix("http://")) }
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "callmind_backend"
        private const val NOTIFICATION_ID = 7102

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, LocalBackendService::class.java)) }
                .onFailure { Log.w("LocalBackendService", "could not start foreground service", it) }
        }
    }
}
