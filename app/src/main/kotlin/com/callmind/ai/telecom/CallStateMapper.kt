package com.callmind.ai.telecom

enum class CallState(val wireName: String) {
    NEW("new"),
    CONNECTING("connecting"),
    SELECT_PHONE_ACCOUNT("select_phone_account"),
    DIALING("dialing"),
    RINGING("ringing"),
    ACTIVE("active"),
    HOLDING("holding"),
    DISCONNECTING("disconnecting"),
    DISCONNECTED("disconnected"),
    PULLING("pulling"),
    AUDIO_PROCESSING("audio_processing"),
    SIMULATED_RINGING("simulated_ringing"),
    UNKNOWN("unknown"),
}

object CallStateMapper {
    const val STATE_NEW = 0
    const val STATE_DIALING = 1
    const val STATE_RINGING = 2
    const val STATE_HOLDING = 3
    const val STATE_ACTIVE = 4
    const val STATE_DISCONNECTED = 7
    const val STATE_SELECT_PHONE_ACCOUNT = 8
    const val STATE_CONNECTING = 9
    const val STATE_DISCONNECTING = 10
    const val STATE_PULLING_CALL = 11
    const val STATE_AUDIO_PROCESSING = 12
    const val STATE_SIMULATED_RINGING = 13

    fun fromAndroidState(state: Int): CallState = when (state) {
        STATE_NEW -> CallState.NEW
        STATE_CONNECTING -> CallState.CONNECTING
        STATE_SELECT_PHONE_ACCOUNT -> CallState.SELECT_PHONE_ACCOUNT
        STATE_DIALING -> CallState.DIALING
        STATE_RINGING -> CallState.RINGING
        STATE_ACTIVE -> CallState.ACTIVE
        STATE_HOLDING -> CallState.HOLDING
        STATE_DISCONNECTING -> CallState.DISCONNECTING
        STATE_DISCONNECTED -> CallState.DISCONNECTED
        STATE_PULLING_CALL -> CallState.PULLING
        STATE_AUDIO_PROCESSING -> CallState.AUDIO_PROCESSING
        STATE_SIMULATED_RINGING -> CallState.SIMULATED_RINGING
        else -> CallState.UNKNOWN
    }
}
