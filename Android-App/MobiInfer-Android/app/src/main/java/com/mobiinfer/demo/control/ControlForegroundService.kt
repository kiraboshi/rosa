package com.mobiinfer.demo.control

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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mobiinfer.demo.LocalApiForegroundPolicy
import com.mobiinfer.demo.ModelManagerActivity
import com.mobiinfer.demo.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process out of the freezer while the control endpoint is on, and
 * says so: a notification that the endpoint is on, where, and a way to turn
 * it off. It holds no wake lock: with the phone asleep the endpoint sleeps
 * too, which is right for a way in that is asked for, never needed.
 */
class ControlForegroundService : Service() {

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var watching: Job? = null
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // This comes before anything else, whoever started the service and whatever it asked for.
        if (!foreground) {
            val asked = intent?.getIntExtra(EXTRA_PORT, 0) ?: 0
            if (!startForegroundWith(buildNotification(asked.takeIf { it > 0 } ?: ControlController.info.value.port))) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            foreground = true
        }
        if (intent?.action == ACTION_STOP) {
            // The notification's own button: off, as the switch in Settings does it.
            scope.launch(NonCancellable) { ControlController.setEnabled(applicationContext, false) }
            return START_NOT_STICKY
        }
        val port = intent?.getIntExtra(EXTRA_PORT, 0) ?: 0
        if (port <= 0 || !ControlController.isRunning) {
            stopForegroundCompat()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (watching?.isActive != true) {
            watching = scope.launch {
                ControlController.info.collect { info ->
                    if (!info.running) {
                        stopForegroundCompat()
                        stopSelf()
                    } else if (info.port != port) {
                        post(buildNotification(info.port))
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timed out (startId=$startId); the control endpoint goes on without it")
        stopForegroundCompat()
        stopSelf(startId)
    }

    override fun onDestroy() {
        watching?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundWith(notification: Notification): Boolean = try {
        val type = LocalApiForegroundPolicy.foregroundServiceTypeForSdk(Build.VERSION.SDK_INT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && type != 0) {
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (e: Exception) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
            Log.w(TAG, "startForeground blocked by background restriction; the control endpoint listens without the notification")
        } else {
            Log.w(TAG, "startForeground failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        false
    }

    private fun stopForegroundCompat() {
        foreground = false
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "stopForeground failed: ${e.message}")
        }
    }

    private fun post(notification: Notification) {
        runCatching { ContextCompat.getSystemService(this, NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification) }
    }

    private fun buildNotification(port: Int): Notification {
        val open = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            Intent(this, ModelManagerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            REQUEST_STOP,
            Intent(this, ControlForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle(getString(R.string.control_notification_title))
            .setContentText(getString(R.string.control_notification_text, "${ControlSettings.BIND_HOST}:$port"))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.control_notification_stop), stop)
            .build()
    }

    companion object {
        private const val TAG = "ControlFgService"
        internal const val CHANNEL_ID = "control_endpoint"
        internal const val NOTIFICATION_ID = 0xA9_30
        private const val REQUEST_OPEN = 300
        private const val REQUEST_STOP = 301

        const val ACTION_STOP = "com.mobiinfer.demo.action.CONTROL_STOP"
        const val EXTRA_PORT = "port"

        fun start(context: Context, port: Int) {
            val app = context.applicationContext
            ensureChannel(app)
            try {
                ContextCompat.startForegroundService(
                    app,
                    Intent(app, ControlForegroundService::class.java).putExtra(EXTRA_PORT, port),
                )
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                    Log.w(TAG, "Foreground service start blocked by background restriction")
                } else {
                    Log.w(TAG, "Unable to start the foreground service: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            runCatching { app.stopService(Intent(app, ControlForegroundService::class.java)) }
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = ContextCompat.getSystemService(context, NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.control_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.control_notification_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }
}
