package com.oleg.androidagent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AgentRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        try {
            val store = SecretStore(context)
            Telemetry.buffer = EventBuffer(store)
            if (AgentWanted(store).wanted(store.config())) {
                context.startForegroundService(Intent(context, AgentService::class.java).setAction("RESUME"))
            }
        } catch (_: Exception) {
            Telemetry.log("service_start_refused", ok = false)
        }
    }
}
