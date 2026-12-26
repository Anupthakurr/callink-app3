package com.callmind.ai.telecom

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.telecom.Call
import android.telecom.DisconnectCause
import android.util.Log
import com.callmind.ai.R
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.ui.InCallActivity

/**
 * Posts high-priority incoming and ongoing call notifications (`CallStyle` on Android 12+)
 * with a `fullScreenIntent` so incoming calls reliably reach GoCall.AI when the app is closed,
 * in the background, or on the lock screen (preventing Telecom's ~2.5s UI watchdog from
 * unbinding and falling back to the system Phone app).
 */
object CallNotificationManager {
    private const val TAG = "CallNotificationMgr"
    private const val CHANNEL_INCOMING_ID = "gocall_incoming_calls_v1"
    private const val CHANNEL_ONGOING_ID = "gocall_ongoing_calls_v1"
    private const val CHANNEL_MISSED_ID = "gocall_missed_calls_v1"
    private const val MISSED_GROUP_KEY = "gocall_missed_calls"
    private const val NOTIFICATION_ID_BASE = 7200
    private const val MISSED_NOTIFICATION_ID_BASE = 12_000

    const val ACTION_ANSWER_AI = "com.callmind.ai.action.ANSWER_AI"
    const val ACTION_ANSWER_MANUAL = "com.callmind.ai.action.ANSWER_MANUAL"
    const val ACTION_DECLINE = "com.callmind.ai.action.DECLINE"
    const val ACTION_HANGUP = "com.callmind.ai.action.HANGUP"
    const val ACTION_CALLBACK = "com.callmind.ai.action.CALLBACK"
    const val EXTRA_CALL_ID = "extra_call_id"
    const val EXTRA_NUMBER = "extra_number"
    const val EXTRA_OPEN_TAB = "extra_open_tab"
    const val EXTRA_NOTIFICATION_ACTION = "extra_notification_action"

    fun showOrUpdate(context: Context, callId: String, call: Call) {
        val state = CallRegistry.androidState(call)
        if (state == Call.STATE_DISCONNECTED || state == Call.STATE_DISCONNECTING) {
            cancel(context, callId)
            return
        }

        val appCtx = context.applicationContext
        val manager = appCtx.getSystemService(NotificationManager::class.java) ?: return
        ensureChannels(manager)

        val number = call.details?.handle?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: "Unknown number"
        val displayName = resolveCallerLabel(appCtx, call, number)
        val isIncomingRinging = shouldUseIncomingStyle(
            state = state,
            callDirection = call.details?.callDirection ?: Call.Details.DIRECTION_UNKNOWN,
        )
        val isAiActive = CallMindBackend.isAiActiveFor(callId)
        val geminiReady = runCatching { CallMindBackend.settings().geminiConfigured }.getOrDefault(false)

        val openCallPi = activityPendingIntent(
            appCtx,
            requestCode(callId, 1),
            callId,
            action = null,
        )
        val notifId = notificationId(callId)

        val notification = if (isIncomingRinging) {
            buildIncomingNotification(
                appCtx = appCtx,
                callId = callId,
                displayName = displayName,
                number = number,
                openCallPi = openCallPi,
                geminiReady = geminiReady,
            )
        } else {
            val statusText = when {
                isAiActive -> "AI handling call · $number"
                state == Call.STATE_HOLDING -> "Call on hold · $number"
                state == Call.STATE_DIALING || state == Call.STATE_CONNECTING -> "Calling... · $number"
                state == Call.STATE_SELECT_PHONE_ACCOUNT -> "Choose SIM · $number"
                else -> "Ongoing call · $number"
            }
            buildOngoingNotification(
                appCtx = appCtx,
                callId = callId,
                displayName = displayName,
                statusText = statusText,
                openCallPi = openCallPi,
            )
        }

        runCatching {
            manager.notify(notifId, notification)
        }.onFailure { err ->
            Log.w(TAG, "CallStyle notify failed; falling back to standard CATEGORY_CALL notification", err)
            val fallback = buildFallbackNotification(
                appCtx = appCtx,
                callId = callId,
                displayName = displayName,
                subtitle = if (isIncomingRinging) "Incoming call · $number" else "Ongoing call · $number",
                isIncoming = isIncomingRinging,
                openCallPi = openCallPi,
                geminiReady = geminiReady,
            )
            runCatching { manager.notify(notifId, fallback) }
        }
    }

    fun cancel(context: Context, callId: String) {
        val manager = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(notificationId(callId))
    }

    fun cancelMissed(context: Context, callId: String) {
        val manager = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(missedNotificationId(callId))
    }

    fun notificationId(callId: String): Int =
        NOTIFICATION_ID_BASE + (callId.hashCode() and 0x0FFF)

    fun missedNotificationId(callId: String): Int =
        MISSED_NOTIFICATION_ID_BASE + (callId.hashCode() and 0x0FFF)

    internal fun shouldUseIncomingStyle(state: Int, callDirection: Int): Boolean =
        state == Call.STATE_RINGING && callDirection == Call.Details.DIRECTION_INCOMING

    internal fun isMissedCall(
        direction: Int,
        wasAnswered: Boolean,
        wasRejected: Boolean,
        disconnectCauseCode: Int,
    ): Boolean {
        if (direction != Call.Details.DIRECTION_INCOMING) return false
        if (wasAnswered || wasRejected) return false
        return disconnectCauseCode == DisconnectCause.MISSED ||
            disconnectCauseCode == DisconnectCause.CANCELED ||
            disconnectCauseCode == DisconnectCause.REMOTE ||
            disconnectCauseCode == DisconnectCause.UNKNOWN
    }

    /** Posts a standard Android missed-call notification with icon badge and one-tap Call back. */
    fun showMissedCall(context: Context, callId: String, call: Call, fallbackNumber: String? = null) {
        val appCtx = context.applicationContext
        val manager = appCtx.getSystemService(NotificationManager::class.java) ?: return
        ensureChannels(manager)

        val number = call.details?.handle?.schemeSpecificPart?.takeIf { it.isNotBlank() }
            ?: fallbackNumber?.takeIf { it.isNotBlank() }
            ?: "Unknown number"
        val displayName = resolveCallerLabel(appCtx, call, number)

        val openLogsPi = PendingIntent.getActivity(
            appCtx,
            requestCode(callId, 10),
            Intent(appCtx, com.callmind.ai.ui.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_OPEN_TAB, "history")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = Notification.Builder(appCtx, CHANNEL_MISSED_ID)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(displayName)
            .setContentText(if (displayName == number) "Missed call" else "Missed call, $number")
            .setCategory(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Notification.CATEGORY_MISSED_CALL
                } else {
                    Notification.CATEGORY_CALL
                },
            )
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            .setNumber(1)
            .setGroup(MISSED_GROUP_KEY)
            .setContentIntent(openLogsPi)

        if (number != "Unknown number") {
            val callBackPi = PendingIntent.getBroadcast(
                appCtx,
                requestCode(callId, 11),
                Intent(appCtx, CallNotificationActionReceiver::class.java).apply {
                    action = ACTION_CALLBACK
                    putExtra(EXTRA_CALL_ID, callId)
                    putExtra(EXTRA_NUMBER, number)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(appCtx, R.drawable.ic_call),
                    "Call back",
                    callBackPi,
                ).build(),
            )
        }

        runCatching {
            manager.notify(missedNotificationId(callId), builder.build())
        }.onFailure { err ->
            Log.w(TAG, "could not post missed call notification for $callId", err)
        }
    }

    private fun buildIncomingNotification(
        appCtx: Context,
        callId: String,
        displayName: String,
        number: String,
        openCallPi: PendingIntent,
        geminiReady: Boolean,
    ): Notification {
        val answerManualPi = activityPendingIntent(appCtx, requestCode(callId, 2), callId, ACTION_ANSWER_MANUAL)
        val answerAiPi = activityPendingIntent(appCtx, requestCode(callId, 3), callId, ACTION_ANSWER_AI)
        val declinePi = broadcastPendingIntent(appCtx, requestCode(callId, 4), callId, ACTION_DECLINE)

        val builder = Notification.Builder(appCtx, CHANNEL_INCOMING_ID)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(displayName)
            .setContentText(if (displayName == number) "Incoming call · GoCall.AI" else "Incoming · $number")
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(openCallPi)
            .setFullScreenIntent(openCallPi, true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caller = Person.Builder()
                .setName(displayName)
                .setImportant(true)
                .build()
            builder.setStyle(Notification.CallStyle.forIncomingCall(caller, declinePi, answerManualPi))
            if (geminiReady) {
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(appCtx, R.drawable.ic_spark),
                        "AI Answer",
                        answerAiPi,
                    ).build(),
                )
            }
        } else {
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_MAX)
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(appCtx, R.drawable.ic_call),
                    "Decline",
                    declinePi,
                ).build(),
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(appCtx, R.drawable.ic_call),
                    "Answer",
                    answerManualPi,
                ).build(),
            )
            if (geminiReady) {
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(appCtx, R.drawable.ic_spark),
                        "AI Answer",
                        answerAiPi,
                    ).build(),
                )
            }
        }
        return builder.build()
    }

    private fun buildOngoingNotification(
        appCtx: Context,
        callId: String,
        displayName: String,
        statusText: String,
        openCallPi: PendingIntent,
    ): Notification {
        val hangupPi = broadcastPendingIntent(appCtx, requestCode(callId, 5), callId, ACTION_HANGUP)

        val builder = Notification.Builder(appCtx, CHANNEL_ONGOING_ID)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(displayName)
            .setContentText(statusText)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setUsesChronometer(true)
            .setContentIntent(openCallPi)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caller = Person.Builder()
                .setName(displayName)
                .setImportant(true)
                .build()
            builder.setStyle(Notification.CallStyle.forOngoingCall(caller, hangupPi))
        } else {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(appCtx, R.drawable.ic_call),
                    "Hang up",
                    hangupPi,
                ).build(),
            )
        }
        return builder.build()
    }

    private fun buildFallbackNotification(
        appCtx: Context,
        callId: String,
        displayName: String,
        subtitle: String,
        isIncoming: Boolean,
        openCallPi: PendingIntent,
        geminiReady: Boolean,
    ): Notification {
        val builder = Notification.Builder(
            appCtx,
            if (isIncoming) CHANNEL_INCOMING_ID else CHANNEL_ONGOING_ID,
        )
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(displayName)
            .setContentText(subtitle)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(openCallPi)
        if (isIncoming) {
            builder.setFullScreenIntent(openCallPi, true)
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(appCtx, R.drawable.ic_call),
                    "Decline",
                    broadcastPendingIntent(appCtx, requestCode(callId, 4), callId, ACTION_DECLINE),
                ).build(),
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(appCtx, R.drawable.ic_call),
                    "Answer",
                    activityPendingIntent(appCtx, requestCode(callId, 2), callId, ACTION_ANSWER_MANUAL),
                ).build(),
            )
            if (geminiReady) {
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(appCtx, R.drawable.ic_spark),
                        "AI Answer",
                        activityPendingIntent(appCtx, requestCode(callId, 3), callId, ACTION_ANSWER_AI),
                    ).build(),
                )
            }
        } else {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(appCtx, R.drawable.ic_call),
                    "Hang up",
                    broadcastPendingIntent(appCtx, requestCode(callId, 5), callId, ACTION_HANGUP),
                ).build(),
            )
        }
        return builder.build()
    }

    private fun ensureChannels(manager: NotificationManager) {
        // Telecom's own Ringer handles ringtone and vibration; keep notification silent so it never double-rings.
        val incoming = NotificationChannel(
            CHANNEL_INCOMING_ID,
            "Incoming calls",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Full-screen and heads-up incoming call alerts for GoCall.AI."
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
            setBypassDnd(true)
            setShowBadge(true)
        }
        val ongoing = NotificationChannel(
            CHANNEL_ONGOING_ID,
            "Ongoing calls",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Active call status notification for GoCall.AI."
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        val missed = NotificationChannel(
            CHANNEL_MISSED_ID,
            "Missed calls",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Missed call alerts shown on the lock screen and home screen."
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
        }
        manager.createNotificationChannel(incoming)
        manager.createNotificationChannel(ongoing)
        manager.createNotificationChannel(missed)
    }

    private fun resolveCallerLabel(context: Context, call: Call, fallbackNumber: String): String {
        call.details?.callerDisplayName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            call.details?.contactDisplayName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        if (fallbackNumber.isBlank() || fallbackNumber == "Unknown number") return "Unknown number"
        return runCatching {
            val uri = android.net.Uri.withAppendedPath(
                android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                android.net.Uri.encode(fallbackNumber),
            )
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim() else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackNumber
    }

    private fun activityPendingIntent(
        context: Context,
        reqCode: Int,
        callId: String,
        action: String?,
    ): PendingIntent {
        val intent = Intent(context, InCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_CALL_ID, callId)
            if (action != null) putExtra(EXTRA_NOTIFICATION_ACTION, action)
        }
        return PendingIntent.getActivity(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun broadcastPendingIntent(
        context: Context,
        reqCode: Int,
        callId: String,
        action: String,
    ): PendingIntent {
        val intent = Intent(context, CallNotificationActionReceiver::class.java).apply {
            this.action = action
            putExtra(EXTRA_CALL_ID, callId)
        }
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun requestCode(callId: String, salt: Int): Int =
        ((callId.hashCode() and 0x0FFFFFFF) xor (salt * 131_542))
}
