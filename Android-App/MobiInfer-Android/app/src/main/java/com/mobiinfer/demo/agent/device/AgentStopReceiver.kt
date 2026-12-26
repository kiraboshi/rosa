package com.mobiinfer.demo.agent.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mobiinfer.demo.agent.AgentRuntimeProvider

/** The Stop of the control notification: the mark goes, and with it the run that was operating the phone. */
class AgentStopReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP) return
        ControlBannerOverlay.stop()
        AgentRuntimeProvider.peek()?.abort()
    }

    companion object {
        const val ACTION_STOP = "com.mobiinfer.demo.action.AGENT_STOP_CONTROL"
    }
}
