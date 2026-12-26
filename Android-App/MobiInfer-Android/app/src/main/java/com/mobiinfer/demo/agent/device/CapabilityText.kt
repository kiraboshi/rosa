package com.mobiinfer.demo.agent.device

import android.content.Context
import com.mobiinfer.demo.R

/** What the consent dialog calls each capability, in the user's language. */
object CapabilityText {

    /** A noun: "the clipboard". */
    fun label(context: Context, capability: Capability): String = context.getString(
        when (capability) {
            Capability.APPS -> R.string.capability_apps
            Capability.FILES -> R.string.capability_files
            Capability.CLIPBOARD -> R.string.capability_clipboard
            Capability.ALERTS -> R.string.capability_alerts
            Capability.ALARMS -> R.string.capability_alarms
            Capability.FLASHLIGHT -> R.string.capability_flashlight
            Capability.FEEDBACK -> R.string.capability_feedback
            Capability.SPEECH -> R.string.capability_speech
            Capability.CAMERA -> R.string.capability_camera
            Capability.MICROPHONE -> R.string.capability_microphone
            Capability.LOCATION -> R.string.capability_location
            Capability.CONTACTS -> R.string.capability_contacts
            Capability.SMS -> R.string.capability_sms
            Capability.CALL_LOG -> R.string.capability_call_log
            Capability.CALENDAR -> R.string.capability_calendar
            Capability.MESSAGES -> R.string.capability_messages
            Capability.SETTINGS -> R.string.capability_settings
            Capability.LOGS -> R.string.capability_logs
            Capability.SCREEN -> R.string.capability_screen
            Capability.ACCESSIBILITY -> R.string.capability_accessibility
            Capability.NOTIFICATIONS -> R.string.capability_notifications
            Capability.SHELL -> R.string.capability_shell
            Capability.REFLECTION -> R.string.capability_reflection
            Capability.PLUGINS -> R.string.capability_plugins
            Capability.ONLINE_MODEL -> R.string.capability_online_model
            Capability.DECISIONS -> R.string.capability_decisions
            Capability.HTTP -> R.string.capability_http
        }
    )

    /** A verb phrase: "read and write what you copied". */
    fun purpose(context: Context, capability: Capability): String = context.getString(
        when (capability) {
            Capability.APPS -> R.string.capability_purpose_apps
            Capability.FILES -> R.string.capability_purpose_files
            Capability.CLIPBOARD -> R.string.capability_purpose_clipboard
            Capability.ALERTS -> R.string.capability_purpose_alerts
            Capability.ALARMS -> R.string.capability_purpose_alarms
            Capability.FLASHLIGHT -> R.string.capability_purpose_flashlight
            Capability.FEEDBACK -> R.string.capability_purpose_feedback
            Capability.SPEECH -> R.string.capability_purpose_speech
            Capability.CAMERA -> R.string.capability_purpose_camera
            Capability.MICROPHONE -> R.string.capability_purpose_microphone
            Capability.LOCATION -> R.string.capability_purpose_location
            Capability.CONTACTS -> R.string.capability_purpose_contacts
            Capability.SMS -> R.string.capability_purpose_sms
            Capability.CALL_LOG -> R.string.capability_purpose_call_log
            Capability.CALENDAR -> R.string.capability_purpose_calendar
            Capability.MESSAGES -> R.string.capability_purpose_messages
            Capability.SETTINGS -> R.string.capability_purpose_settings
            Capability.LOGS -> R.string.capability_purpose_logs
            Capability.SCREEN -> R.string.capability_purpose_screen
            Capability.ACCESSIBILITY -> R.string.capability_purpose_accessibility
            Capability.NOTIFICATIONS -> R.string.capability_purpose_notifications
            Capability.SHELL -> R.string.capability_purpose_shell
            Capability.REFLECTION -> R.string.capability_purpose_reflection
            Capability.PLUGINS -> R.string.capability_purpose_plugins
            Capability.ONLINE_MODEL -> R.string.capability_purpose_online_model
            Capability.DECISIONS -> R.string.capability_purpose_decisions
            Capability.HTTP -> R.string.capability_purpose_http
        }
    )
}
