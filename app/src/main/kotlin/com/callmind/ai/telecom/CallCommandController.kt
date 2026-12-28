package com.callmind.ai.telecom

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyManager
import android.util.Log
import com.callmind.ai.security.NativeVault
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Direct in-process Android Telecom controller used by both the UI and the embedded backend.
 */
class CallCommandController(context: Context) {
    data class Result(val ok: Boolean, val error: String? = null)
    data class SimOption(val id: String, val label: String, val handle: PhoneAccountHandle)

    private val appContext = context.applicationContext
    private val telecomManager = appContext.getSystemService(TelecomManager::class.java)
    private val telephonyManager = appContext.getSystemService(TelephonyManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun availableSimAccounts(): List<SimOption> = runCatching {
        telecomManager.callCapablePhoneAccounts
    }.getOrDefault(emptyList()).let(::mapSimOptions)

    fun simOptionsForCall(call: Call): List<SimOption> {
        val extras = call.details.extras
        val fromExtras = if (extras != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelableArrayList(EXTRA_AVAILABLE_ACCOUNTS, PhoneAccountHandle::class.java)
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelableArrayList(EXTRA_AVAILABLE_ACCOUNTS)
            }
        } else {
            null
        }
        val handles = fromExtras?.takeIf { it.isNotEmpty() }
            ?: runCatching { telecomManager.callCapablePhoneAccounts }.getOrDefault(emptyList())
        return mapSimOptions(handles)
    }

    fun selectPhoneAccount(
        callId: String,
        handle: PhoneAccountHandle,
        callback: (Result) -> Unit,
    ) = withCall(callId, callback) {
        it.phoneAccountSelected(handle, false)
        Result(true)
    }

    private fun mapSimOptions(handles: List<PhoneAccountHandle>): List<SimOption> {
        val sorted = handles.sortedBy { handle ->
            runCatching {
                telecomManager.getPhoneAccount(handle)?.extras?.getInt(EXTRA_SORT_ORDER, Int.MAX_VALUE)
                    ?: Int.MAX_VALUE
            }.getOrDefault(Int.MAX_VALUE)
        }
        return sorted.mapIndexed { index, handle ->
            val rawLabel = runCatching {
                telecomManager.getPhoneAccount(handle)?.label?.toString()?.trim()
            }.getOrNull().orEmpty()
            val label = if (rawLabel.isNotEmpty()) "SIM ${index + 1} · $rawLabel" else "SIM ${index + 1}"
            SimOption(id = handle.id, label = label, handle = handle)
        }
    }

    private fun resolvePhoneAccount(preferredId: String?): PhoneAccountHandle? {
        val accounts = runCatching { telecomManager.callCapablePhoneAccounts }.getOrDefault(emptyList())
        val wanted = preferredId?.trim().orEmpty()
        if (wanted.isNotEmpty()) {
            accounts.firstOrNull { it.id == wanted }?.let { return it }
        }
        return if (accounts.size == 1) accounts.first() else null
    }

    fun dial(
        callId: String,
        number: String,
        useAi: Boolean = false,
        prompt: String? = null,
        voice: String? = null,
        phoneAccountId: String? = null,
        callback: (Result) -> Unit,
    ) {
        post(callback) {
            if (appContext.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
                return@post Result(false, "call_phone_permission_missing")
            }
            val clean = number.trim()
            if (clean.isEmpty()) return@post Result(false, "number_required")
            if (telephonyManager.isEmergencyNumber(clean)) {
                return@post Result(false, "emergency_number_not_allowed")
            }

            val extras = Bundle()
            resolvePhoneAccount(phoneAccountId)?.let { handle ->
                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            }

            CallRegistry.reserveOutgoing(callId, clean, useAi, prompt, voice)
            try {
                telecomManager.placeCall(Uri.fromParts("tel", clean, null), extras)
                Result(true)
            } catch (e: SecurityException) {
                CallRegistry.cancelOutgoingReservation(callId)
                Result(false, "telecom_permission_denied")
            } catch (e: Exception) {
                CallRegistry.cancelOutgoingReservation(callId)
                Result(false, e.message ?: "telecom_action_failed")
            }
        }
    }

    fun answer(callId: String, callback: (Result) -> Unit) = withCall(callId, callback) {
        it.answer(VideoProfile.STATE_AUDIO_ONLY)
        Result(true)
    }

    fun reject(callId: String, callback: (Result) -> Unit) = withCall(callId, callback) {
        CallRegistry.markRejected(callId)
        try {
            it.reject(false, null)
            Result(true)
        } catch (e: Exception) {
            CallRegistry.clearRejected(callId)
            throw e
        }
    }

    fun hangup(callId: String, callback: (Result) -> Unit) = withCall(callId, callback) {
        it.disconnect()
        Result(true)
    }

    fun hold(callId: String, callback: (Result) -> Unit) = withCall(callId, callback) {
        it.hold()
        Result(true)
    }

    fun unhold(callId: String, callback: (Result) -> Unit) = withCall(callId, callback) {
        it.unhold()
        Result(true)
    }

    fun dtmf(callId: String, digits: String, callback: (Result) -> Unit) = withCall(callId, callback) {
        val clean = digits.filter { it in "0123456789*#" }
        if (clean.isEmpty()) return@withCall Result(false, "invalid_dtmf_digits")
        playDtmfSequence(it, clean)
        Result(true)
    }

    /** Moves an active call into background audio processing (silent handset, AI routed). */
    fun enterAudioProcessing(callId: String): Boolean {
        if (!NativeVault.isVerifiedOk(appContext)) return false
        val call = CallRegistry.get(callId) ?: return false
        val state = CallRegistry.androidState(call)
        if (state == Call.STATE_AUDIO_PROCESSING) return true
        if (state != Call.STATE_ACTIVE) return false
        return runCatching {
            ensureHiddenApiExemption()
            Call::class.java.getMethod(NativeVault.str(NativeVault.ID_ENTER_BG_AUDIO)).invoke(call)
            true
        }.onFailure {
            Log.w(TAG, "enterBackgroundAudioProcessing failed for $callId", it)
        }.getOrDefault(false)
    }

    /** Returns a call from silent AI mode back to the handset speaker/mic. */
    fun exitAudioProcessing(callId: String): Boolean {
        val call = CallRegistry.get(callId) ?: return false
        if (CallRegistry.androidState(call) != Call.STATE_AUDIO_PROCESSING) return false
        return runCatching {
            ensureHiddenApiExemption()
            Call::class.java
                .getMethod(NativeVault.str(NativeVault.ID_EXIT_BG_AUDIO), Boolean::class.javaPrimitiveType)
                .invoke(call, false)
            true
        }.onFailure {
            Log.w(TAG, "exitBackgroundAudioProcessing failed for $callId", it)
        }.getOrDefault(false)
    }

    private fun ensureHiddenApiExemption() {
        if (hiddenApiExempted) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HiddenApiBypass.addHiddenApiExemptions(NativeVault.str(NativeVault.ID_TELECOM_CALL_SIG))
        }
        hiddenApiExempted = true
    }

    private fun withCall(callId: String, callback: (Result) -> Unit, action: (Call) -> Result) {
        post(callback) {
            val call = CallRegistry.get(callId) ?: return@post Result(false, "call_not_found")
            action(call)
        }
    }

    private fun post(callback: (Result) -> Unit, block: () -> Result) {
        mainHandler.post {
            val result = try {
                block()
            } catch (_: SecurityException) {
                Result(false, "telecom_permission_denied")
            } catch (e: Exception) {
                Result(false, e.message ?: "telecom_action_failed")
            }
            callback(result)
        }
    }

    private fun playDtmfSequence(call: Call, digits: String) {
        fun playAt(index: Int) {
            if (index >= digits.length) return
            call.playDtmfTone(digits[index])
            mainHandler.postDelayed({
                call.stopDtmfTone()
                mainHandler.postDelayed({ playAt(index + 1) }, DTMF_GAP_MS)
            }, DTMF_TONE_MS)
        }
        playAt(0)
    }

    private companion object {
        const val TAG = "CallCommandController"
        const val DTMF_TONE_MS = 120L
        const val DTMF_GAP_MS = 70L
        const val EXTRA_AVAILABLE_ACCOUNTS = "selectPhoneAccountAccounts"
        const val EXTRA_SORT_ORDER = "android.telecom.extra.SORT_ORDER"

        @Volatile
        var hiddenApiExempted: Boolean = false
    }
}
