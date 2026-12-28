package com.callmind.ai.audio

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.callmind.ai.BuildConfig
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.security.NativeVault
import java.security.MessageDigest

/**
 * Grants the shell-UID call-audio helper (`uid=2000`) a full-duplex kernel Unix socketpair
 * FD (`ParcelFileDescriptor.createSocketPair()`) over Binder.
 *
 * Unlike loopback TCP (throttled/blackholed by OEM firewalls such as Vivo `vivofirewall`)
 * and abstract `LocalSocket` connect (blocked from `shell` -> `untrusted_app` by SELinux),
 * passing an already-connected socketpair FD over Binder uses zero network packets and
 * requires no `unix_stream_socket { connectto }` permission.
 *
 * Security: protected by `android.permission.DUMP` (signature|privileged, held by shell),
 * enforced `Binder.getCallingUid() == Process.SHELL_UID`, active AI call check, and
 * constant-time comparison against the app's random `internalToken`.
 */
class MediaPipeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val callerUid = Binder.getCallingUid()
        if (callerUid != Process.SHELL_UID) {
            Log.w(TAG, "rejected call('$method') from non-shell uid=$callerUid")
            return null
        }
        if (!BuildConfig.DEBUG && !NativeVault.isVerifiedOk(context)) {
            return null
        }
        if (method != NativeVault.str(NativeVault.ID_OPEN_MEDIA_CHANNEL)) return null

        val callId = arg?.trim().orEmpty()
        if (callId.isEmpty() || !CallMindBackend.canAttachMedia(callId)) {
            Log.w(TAG, "rejected open_media_channel for inactive callId=$callId")
            return null
        }

        val supplied = extras?.getString(EXTRA_TOKEN).orEmpty().toByteArray(Charsets.UTF_8)
        val expected = CallMindBackend.internalToken().toByteArray(Charsets.UTF_8)
        if (expected.isEmpty() || !MessageDigest.isEqual(supplied, expected)) {
            Log.w(TAG, "rejected open_media_channel with invalid token for callId=$callId")
            return null
        }

        val pair = try {
            ParcelFileDescriptor.createSocketPair()
        } catch (e: Exception) {
            Log.e(TAG, "createSocketPair failed for $callId", e)
            return null
        }

        val localEnd = pair[0]
        val remoteEnd = pair[1]
        return try {
            if (!CallMindBackend.attachMediaPipe(callId, localEnd)) {
                runCatching { localEnd.close() }
                runCatching { remoteEnd.close() }
                null
            } else {
                Bundle().apply { putParcelable(EXTRA_FD, remoteEnd) }
            }
        } catch (e: Exception) {
            runCatching { localEnd.close() }
            runCatching { remoteEnd.close() }
            Log.e(TAG, "attachMediaPipe failed for $callId", e)
            null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        private const val TAG = "MediaPipeProvider"
        const val METHOD_OPEN_MEDIA_CHANNEL = "open_media_channel"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_FD = "fd"
    }
}
