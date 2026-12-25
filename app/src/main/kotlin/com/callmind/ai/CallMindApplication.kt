package com.callmind.ai

import android.app.Application
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.backend.LocalBackendService
import com.callmind.ai.security.AppSecurity

class CallMindApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val report = AppSecurity.check(this)
        if (!BuildConfig.DEBUG && report.tampered) {
            return
        }
        CallMindBackend.initialize(this)
        LocalBackendService.start(this)
    }
}
