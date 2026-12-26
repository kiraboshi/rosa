package com.mobiinfer.demo

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mobiinfer.demo.agent.AgentRuntimeProvider

/**
 * Foreground keep-alive for an in-flight chat turn or image draw whose
 * Activity is no longer visible.
 *
 * Without it the process becomes a cached app the moment the screen goes away:
 * Android's cached-apps freezer suspends it, the CPU may sleep with the screen
 * off, and the low-memory killer reclaims a process that holds a multi-GB
 * model. [MainActivity] starts it from `onStop()` only while work is running
 * and the user has left "keep running in the background" on, and stops it as
 * soon as the work finishes or the user returns (see [BackgroundRunPolicy]).
 *
 * It owns no generation state. It holds a `specialUse` foreground notification
 * with a Stop action and a [PowerManager.PARTIAL_WAKE_LOCK]; both are released
 * on stop and [onDestroy].
 */
class BackgroundRunService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Log.i(TAG, "Stop requested from the background-run notification (startId=$startId)")
            // Same path as the Stop button in the chat: the stream ends, keeps
            // what it produced so far and persists the conversation.
            LlamaEngine.getInstanceOrNull()?.let { engine ->
                runCatching { engine.cancelGeneration() }
            }
            // An agent run is not the engine's stream of its own; it has to be told too.
            AgentRuntimeProvider.peek()?.abort()
            stopForegroundCompat()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!startForegroundWithNotification()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        acquireWakeLock()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // `specialUse` has no timeout on AOSP, but some OEM builds impose one.
        // Release everything within the grace window. The run itself is the
        // user's work and is left alone: it simply loses its keep-alive.
        Log.w(
            TAG,
            "Foreground service timeout reached (startId=$startId, fgsType=$fgsType); releasing resources and stopping"
        )
        stopForegroundCompat()
        releaseWakeLock()
        stopSelf(startId)
    }

    override fun onDestroy() {
        stopForegroundCompat()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startForegroundWithNotification(): Boolean {
        return try {
            val fgsType = LocalApiForegroundPolicy.foregroundServiceTypeForSdk(Build.VERSION.SDK_INT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && fgsType != 0) {
                startForeground(NOTIFICATION_ID, buildNotification(), fgsType)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
            isRunning = true
            true
        } catch (e: Exception) {
            isRunning = false
            // Android 12+ may throw ForegroundServiceStartNotAllowedException or
            // SecurityException when the app is background-restricted; the run
            // continues without its keep-alive rather than crashing.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                Log.w(TAG, "startForeground blocked by background restriction; the run continues unprotected", e)
            } else {
                Log.w(TAG, "startForeground failed: ${e.javaClass.simpleName}: ${e.message}")
            }
            false
        }
    }

    private fun stopForegroundCompat() {
        isRunning = false
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "stopForeground failed: ${e.message}")
        }
    }

    private fun acquireWakeLock() {
        try {
            val existing = wakeLock
            if (existing != null) {
                if (!existing.isHeld) {
                    existing.acquire(WAKE_LOCK_TIMEOUT_MS)
                }
                return
            }
            val pm = ContextCompat.getSystemService(this, PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquire failed: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock release failed: ${e.message}")
        }
        wakeLock = null
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, BackgroundRunService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            REQUEST_CODE_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val text = getString(R.string.background_run_notification_text)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.background_run_notification_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPi)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.stop_generating),
                stopPi,
            )
            .build()
    }

    companion object {
        private const val TAG = "BackgroundRunService"
        internal const val CHANNEL_ID = "background_run"
        internal const val NOTIFICATION_ID = 0xA9_30
        private const val REQUEST_CODE_OPEN = 110
        private const val REQUEST_CODE_STOP = 111

        internal const val ACTION_STOP = "com.mobiinfer.demo.action.BACKGROUND_RUN_STOP"
        internal const val WAKE_LOCK_TAG = "MobiInfer:BackgroundRunWakeLock"
        // Safety cap for PARTIAL_WAKE_LOCK while the run is in flight (renewed on
        // every start and always released on stop).
        internal const val WAKE_LOCK_TIMEOUT_MS = 12L * 60 * 60 * 1000L

        // True once startForeground() succeeded and false again after
        // stopForeground(); see [startRequested] for the window in between.
        @Volatile
        internal var isRunning: Boolean = false
            private set

        // Set synchronously by [start] so a [stop] that arrives before the
        // service has come up still reaches it: otherwise a run that ends
        // within a few milliseconds of leaving the screen would leave the
        // notification up for good.
        @Volatile
        private var startRequested: Boolean = false

        /**
         * Must be called while the app is still visible or leaving it (the
         * transition grace window); Android 12+ forbids background starts.
         */
        fun start(context: Context) {
            val appCtx = context.applicationContext
            ensureNotificationChannel(appCtx)
            startRequested = true
            try {
                ContextCompat.startForegroundService(
                    appCtx,
                    Intent(appCtx, BackgroundRunService::class.java),
                )
            } catch (e: Exception) {
                startRequested = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    Log.w(TAG, "Foreground service start blocked by background restriction; the run continues unprotected", e)
                } else {
                    Log.w(TAG, "Unable to start background-run service: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }

        fun stop(context: Context) {
            if (!startRequested && !isRunning) return
            startRequested = false
            val appCtx = context.applicationContext
            try {
                appCtx.stopService(Intent(appCtx, BackgroundRunService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Unable to stop background-run service: ${e.message}")
            }
        }

        private fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = ContextCompat.getSystemService(context, NotificationManager::class.java)
                ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.background_run_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.background_run_notification_channel_desc)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }
    }
}
