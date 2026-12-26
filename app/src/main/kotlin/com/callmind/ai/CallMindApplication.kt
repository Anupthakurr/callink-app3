package com.callmind.ai

import android.app.Application
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.backend.LocalBackendService
import com.callmind.ai.security.AppSecurity
import com.callmind.ai.ui.ThemeHelper

class CallMindApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ThemeHelper.clearLegacyNightOverrideIfNeeded(this)
        val report = AppSecurity.check(this)
        if (!BuildConfig.DEBUG && report.tampered) {
            return
        }
        CallMindBackend.initialize(this)
        LocalBackendService.start(this)
    }
}
