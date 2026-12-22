package com.callmind.ai.shell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.callmind.ai.backend.LocalBackendService

/** Restarts the embedded backend service and shell audio helper after reboot or APK update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in HANDLED) return
        LocalBackendService.start(context)
        if (!ShellLauncher.isPaired(context)) return
        val pending = goAsync()
        Thread {
            try {
                Log.i("BootReceiver", "${intent.action}: ${ShellLauncher.ensureRunning(context)}")
            } finally {
                pending.finish()
            }
        }.start()
    }

    private companion object {
        val HANDLED = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
