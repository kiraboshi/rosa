package com.mobiinfer.demo.agent.device

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import java.io.File

/**
 * What Android tells the app about other apps' notifications. Android binds
 * it only once the user allows the app under Notification access, and only
 * the system may bind it at all. It notes what was posted and does nothing
 * else: the tools read, and only after the user's answer to the capability.
 */
class AgentNotificationService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val notification = sbn.notification ?: return
        // The app's own notifications are no news to the agent, a group's summary repeats what it sums up,
        // and what is going on (a call, music) is posted again and again.
        if (sbn.packageName == packageName || sbn.isOngoing || notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE) ?: extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT) ?: extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
        if (title.isNullOrBlank() && text.isNullOrBlank()) return
        // One that cannot be noted must not take the listener down with it.
        NotificationInbox.note(this, sbn.packageName, title?.toString(), text?.toString(), sbn.postTime)
    }
}

/** The one log of notifications, and what the user has said about the app seeing them. */
object NotificationInbox {
    private var log: NotificationLog? = null

    /** The log in the app's own files, made once. */
    fun log(context: Context): NotificationLog {
        log?.let { return it }
        return synchronized(this) {
            log ?: NotificationLog(File(File(context.applicationContext.filesDir, "agent"), "notifications.jsonl")).also { log = it }
        }
    }

    /** One thread of the app's own, in the order the notifications came: the system's callback thread is not held for a file. */
    private val noting = java.util.concurrent.Executors.newSingleThreadExecutor { work -> Thread(work, "agent-notifications").apply { isDaemon = true } }

    /** Notes what an app posted, off the caller's thread; a note that fails is dropped. */
    fun note(context: Context, app: String, title: String?, text: String?, at: Long) {
        val kept = context.applicationContext
        noting.execute { runCatching { log(kept).add(app, title, text, at) } }
    }

    /** Whether the user lets this app see what other apps notify. */
    fun enabled(context: Context): Boolean =
        runCatching { NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName) }.getOrDefault(false)

    /** The phone's list of apps that may read notifications, where the app's own entry is switched on. */
    fun openSettings(context: Context) {
        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
