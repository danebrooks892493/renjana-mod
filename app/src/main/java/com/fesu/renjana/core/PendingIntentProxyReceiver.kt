package com.fesu.renjana.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.fesu.renjana.utils.RenjanaLog

class PendingIntentProxyReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_PROXY = "com.fesu.renjana.ACTION_PROXY_PENDING_INTENT"
        const val EXTRA_INSTANCE_ID = "RENJANA_INSTANCE_ID"
        const val EXTRA_ORIGINAL_INTENT = "RENJANA_ORIGINAL_INTENT"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val instanceId = intent.getStringExtra(EXTRA_INSTANCE_ID)
        val originalIntent = intent.getParcelableExtra<Intent>(EXTRA_ORIGINAL_INTENT)
        
        if (instanceId != null && originalIntent != null) {
            RenjanaLog.d("PendingIntentProxy", "Routing intent to guest instance: $instanceId")
            // Route the intent to the correct virtualized guest environment
            // e.g., InstanceManager.getInstance(instanceId)?.sendBroadcast(originalIntent)
        } else {
            RenjanaLog.w("PendingIntentProxy", "Missing instanceId or originalIntent in proxy broadcast")
        }
    }
}
