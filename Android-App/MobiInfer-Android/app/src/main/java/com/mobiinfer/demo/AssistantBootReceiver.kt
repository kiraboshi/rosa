package com.mobiinfer.demo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Brings the assistant's bubble back after the phone restarts. The model is
 * not loaded until the app is opened; until then the bubble hands text over.
 */
class AssistantBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        AssistantBubbleService.sync(context)
    }
}
