package com.personal.rc.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.personal.rc.storage.TrustStore

/**
 * Automatically starts AgentForegroundService after device reboot or app update when paired
 * or when Relay mode is enabled so the Agent remains reachable without physical touch.
 */
class AgentBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val trustStore = TrustStore(context.applicationContext)
        if (!trustStore.isPaired() && !trustStore.isRelayEnabled()) {
            return
        }

        Log.i("AgentBootReceiver", "Starting AgentForegroundService after $action")
        val serviceIntent = Intent(context.applicationContext, AgentForegroundService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.applicationContext.startForegroundService(serviceIntent)
            } else {
                context.applicationContext.startService(serviceIntent)
            }
        } catch (e: Exception) {
            Log.e("AgentBootReceiver", "Failed to auto-start AgentForegroundService: ${e.message}", e)
        }
    }
}
