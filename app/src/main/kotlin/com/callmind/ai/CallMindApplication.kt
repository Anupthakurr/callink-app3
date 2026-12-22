package com.callmind.ai

import android.app.Application
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.backend.LocalBackendService

class CallMindApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CallMindBackend.initialize(this)
        LocalBackendService.start(this)
    }
}
