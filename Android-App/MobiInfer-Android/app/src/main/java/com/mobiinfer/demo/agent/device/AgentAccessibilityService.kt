package com.mobiinfer.demo.agent.device

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

/**
 * The optional service that lets the agent see and operate what is on
 * screen. The user switches it on in the phone's Accessibility settings;
 * while it is off, [screen] is null and the ui tools say so.
 *
 * It reacts to no events: it is only the handle through which the agent
 * reads the screen and acts on it, always after the user's consent and
 * with the control mark on screen.
 */
class AgentAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    // Nothing is done as screens change: the agent looks when it is asked to.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: AgentAccessibilityService? = null

        /** The screen's actions while the service is on; null while it is off. */
        fun screen(): ScreenActions? = instance?.let { AccessibilityScreenActions(it) }

        /** True when the user has switched the service on in the phone's settings. */
        fun enabled(context: Context): Boolean {
            val expected = ComponentName(context, AgentAccessibilityService::class.java)
            val listed = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?.split(':')?.any { ComponentName.unflattenFromString(it) == expected } == true
            return listed || instance != null
        }

        /** Opens the phone's Accessibility settings, where the service is listed by its label. */
        fun openSettings(context: Context) {
            try {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: ActivityNotFoundException) {
            }
        }
    }
}
