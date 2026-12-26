package com.mobiinfer.demo.agent.device

import android.Manifest
import android.content.SharedPreferences

/** How much a "yes" lets the agent do. */
enum class Risk {
    /** Nothing to ask. */
    NONE,

    /** Everyday actions; remembered once allowed for good. */
    LOW,

    /** Personal data, sensors or hardware; asked each time until allowed for good. */
    HIGH,

    /** Reaches other people or the system itself; confirmed on every use. */
    CRITICAL,
}

/** How Android's own grant for a capability is had. */
enum class Grant {
    /** Android is asked nothing. */
    NONE,

    /** A runtime permission, asked for in Android's own dialog the first time it is needed. */
    RUNTIME,

    /** A development permission that only adb can grant; the Permissions & access screen says how. */
    ADB,
}

/**
 * What a tool may touch on the phone. Every device tool names the one it
 * needs, and [CapabilityGuard] is asked before the tool runs.
 */
enum class Capability(
    val risk: Risk,
    /** Android permissions the system itself has to grant; empty when it asks nothing. */
    val permissions: List<String> = emptyList(),
    val grant: Grant = if (permissions.isEmpty()) Grant.NONE else Grant.RUNTIME,
) {
    /** Opening apps, links and the share sheet. */
    APPS(Risk.LOW),

    /** Files in the agent's own workspace. */
    FILES(Risk.LOW),

    /** Reading and writing the clipboard. */
    CLIPBOARD(Risk.LOW),

    /** Posting a notification. */
    ALERTS(Risk.LOW, listOf(Manifest.permission.POST_NOTIFICATIONS)),

    /** Alarms and timers through the clock app. */
    ALARMS(Risk.LOW),

    /** The flashlight. */
    FLASHLIGHT(Risk.LOW),

    /** Vibration. */
    FEEDBACK(Risk.NONE),

    /** Saying something out loud. */
    SPEECH(Risk.NONE),

    /** Taking a picture with the camera app. */
    CAMERA(Risk.HIGH, listOf(Manifest.permission.CAMERA)),

    /** Listening to what is said nearby. */
    MICROPHONE(Risk.HIGH, listOf(Manifest.permission.RECORD_AUDIO)),

    /** The phone's approximate position. */
    LOCATION(Risk.HIGH, listOf(Manifest.permission.ACCESS_COARSE_LOCATION)),

    /** Reading contacts. */
    CONTACTS(Risk.HIGH, listOf(Manifest.permission.READ_CONTACTS)),

    /** Reading the phone's text messages; nothing is ever sent from it. */
    SMS(Risk.HIGH, listOf(Manifest.permission.READ_SMS)),

    /** Reading who was called and when. */
    CALL_LOG(Risk.HIGH, listOf(Manifest.permission.READ_CALL_LOG)),

    /** Reading and adding calendar events. */
    CALENDAR(Risk.HIGH, listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)),

    /** Sending a text message; every message is shown before it goes. */
    MESSAGES(Risk.CRITICAL, listOf(Manifest.permission.SEND_SMS)),

    /** Reading and changing the phone's system settings; granted once over adb. */
    SETTINGS(Risk.HIGH, listOf(Manifest.permission.WRITE_SECURE_SETTINGS), Grant.ADB),

    /** Reading what the phone's system and apps report; granted once over adb. */
    LOGS(Risk.HIGH, listOf(Manifest.permission.READ_LOGS), Grant.ADB),

    /** Reading and operating what is on screen, through the Agent control accessibility service. */
    ACCESSIBILITY(Risk.HIGH),

    /** Reading what other apps notify about; allowed once, in the phone's Notification access settings. */
    NOTIFICATIONS(Risk.HIGH),

    /** Taking a picture of the screen to look at it. */
    SCREEN(Risk.HIGH),

    /** Running shell commands on the phone through Shizuku; every command is shown first. */
    SHELL(Risk.CRITICAL),

    /** Calling Android's own classes directly. */
    REFLECTION(Risk.HIGH),

    /** Writing and running its own plugins and skills. */
    PLUGINS(Risk.HIGH),

    /** Sending a conversation to a model on the internet. */
    ONLINE_MODEL(Risk.HIGH),

    /**
     * Rules that judge what the agent did and act on it. What they judge may
     * go to a model on the internet, and they can start a run or post a
     * notification on their own.
     */
    DECISIONS(Risk.HIGH),

    /** Making requests to the internet from a plugin, with the secrets it was granted in their headers. */
    HTTP(Risk.HIGH),
}

/** What the user decided about a capability, kept between runs. */
enum class Consent { ASK, ALLOW, DENY }

/** The decisions, in the app's private preferences. */
class ConsentStore(private val prefs: SharedPreferences) {

    fun choice(capability: Capability): Consent =
        when (prefs.getString(KEY + capability.name.lowercase(), null)) {
            Consent.ALLOW.name -> Consent.ALLOW
            Consent.DENY.name -> Consent.DENY
            else -> Consent.ASK
        }

    fun set(capability: Capability, consent: Consent) {
        prefs.edit().putString(KEY + capability.name.lowercase(), consent.name).apply()
    }

    /** Forgets every decision, so everything is asked for again. */
    fun clear() {
        prefs.edit().apply { Capability.entries.forEach { remove(KEY + it.name.lowercase()) } }.apply()
    }

    private companion object {
        const val KEY = "agent_consent_"
    }
}
