package com.mobiinfer.demo.agent.device

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.AlarmClock
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.mobiinfer.demo.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * [DeviceActions] on a real phone. Calls that touch Android's UI side take
 * the main thread; everything here runs only after the guard said yes.
 */
class AndroidDeviceActions(private val context: Context) : DeviceActions {

    private suspend fun <T> main(block: () -> T): T = withContext(Dispatchers.Main) { block() }

    override suspend fun openApp(query: String): String = main {
        val pm = context.packageManager
        val installed = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .mapNotNull { resolve ->
                val packageName = resolve.activityInfo?.packageName ?: return@mapNotNull null
                packageName to resolve.loadLabel(pm).toString()
            }
            .distinct()
            .sortedBy { it.second }
        val wanted = query.lowercase(Locale.ROOT)
        val named = installed.filter { it.first.equals(query, true) || it.second.equals(query, true) }
        val matches = named.ifEmpty {
            installed.filter { it.second.lowercase(Locale.ROOT).contains(wanted) || it.first.lowercase(Locale.ROOT).contains(wanted) }
        }
        when (matches.size) {
            0 -> "No installed app is called \"$query\"."
            1 -> {
                val (packageName, label) = matches[0]
                start(pm.getLaunchIntentForPackage(packageName) ?: throw IllegalArgumentException("\"$label\" cannot be opened from here"))
                "Opened $label."
            }
            else ->
                "Several apps match. Ask which one is meant:\n" +
                    matches.take(8).joinToString("\n") { "- ${it.second} (${it.first})" }
        }
    }

    override suspend fun openUrl(url: String): String = main {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            throw IllegalArgumentException("No app on this phone can open that link")
        }
        "Opened the link."
    }

    override suspend fun share(text: String, subject: String?): String = main {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        subject?.let { send.putExtra(Intent.EXTRA_SUBJECT, it) }
        context.startActivity(Intent.createChooser(send, context.getString(R.string.agent_share_title)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        "The share sheet is open; the user picks where it goes."
    }

    override suspend fun setAlarm(hour: Int, minute: Int, message: String?): String = main {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
        message?.takeIf { it.isNotBlank() }?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        start(intent)
        "Set an alarm for " + String.format(Locale.ROOT, "%02d:%02d", hour, minute) + (message?.let { ", labelled \"$it\"" } ?: "") + "."
    }

    override suspend fun startTimer(seconds: Int, label: String?): String = main {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds)
        label?.takeIf { it.isNotBlank() }?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        start(intent)
        val minutes = seconds / 60
        val rest = seconds % 60
        val length = when {
            minutes == 0 -> "$rest seconds"
            rest == 0 -> "$minutes minutes"
            else -> "$minutes minutes $rest seconds"
        }
        "Started a timer for $length."
    }

    override suspend fun notify(title: String, text: String): String = main {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) {
            "The notification was not shown: notifications are off for this app."
        } else {
            manager.createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName(context.getString(R.string.agent_notification_channel))
                    .build()
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .build()
            try {
                manager.notify(NEXT_NOTIFICATION_ID.incrementAndGet(), notification)
                "Posted the notification."
            } catch (_: SecurityException) {
                "The notification was not shown: Android has not allowed notifications for this app."
            }
        }
    }

    override suspend fun clipboardRead(): String = main {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
            ?: throw IllegalStateException("This phone has no clipboard service")
        val clip = clipboard.primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        when {
            clip == null || clip.itemCount == 0 -> "The clipboard is empty."
            text.isEmpty() -> "The clipboard holds something that is not text."
            text.length > MAX_CLIPBOARD_CHARS -> text.take(MAX_CLIPBOARD_CHARS) + "\n\n[Cut at $MAX_CLIPBOARD_CHARS characters.]"
            else -> text
        }
    }

    override suspend fun clipboardWrite(text: String): String = main {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
            ?: throw IllegalStateException("This phone has no clipboard service")
        clipboard.setPrimaryClip(ClipData.newPlainText("agent", text))
        "Copied ${text.length} characters to the clipboard."
    }

    override suspend fun setTorch(on: Boolean): String = main {
        val manager = context.getSystemService(CameraManager::class.java)
            ?: throw IllegalStateException("This phone has no camera service")
        val camera = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: throw IllegalArgumentException("This phone has no flashlight.")
        manager.setTorchMode(camera, on)
        if (on) "The flashlight is on." else "The flashlight is off."
    }

    override suspend fun vibrate(milliseconds: Int): String {
        // From API 31 on, each vibrator sits behind VibratorManager; before, one service serves all.
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        } ?: return "This phone has no vibrator."
        vibrator.vibrate(VibrationEffect.createOneShot(milliseconds.toLong(), VibrationEffect.DEFAULT_AMPLITUDE))
        return "Vibrated for $milliseconds ms."
    }

    override suspend fun deviceInfo(): String = main {
        val battery = context.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val locale = Locale.getDefault()
        buildString {
            append("Model: ").append(Build.MODEL).append(" (").append(Build.MANUFACTURER).append(")\n")
            deviceName()?.let { append("Name: ").append(it).append('\n') }
            append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Language: ").append(locale.toLanguageTag()).append('\n')
            append("Time zone: ").append(java.util.TimeZone.getDefault().id).append('\n')
            append("Battery: ").append(if (battery != null && battery >= 0) "$battery%" else "unknown")
        }
    }

    /** What the owner calls the phone, as the phone's own Settings show it; null when it does not say. */
    private fun deviceName(): String? = try {
        Settings.Global.getString(context.contentResolver, "device_name")?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    private fun start(intent: Intent) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            throw IllegalArgumentException("No app on this phone can do that")
        } catch (e: SecurityException) {
            throw IllegalArgumentException("Android would not allow that: ${e.message}")
        }
    }

    companion object {
        private const val CHANNEL_ID = "agent_notifications"
        private const val MAX_CLIPBOARD_CHARS = 20_000
        private val NEXT_NOTIFICATION_ID = AtomicInteger(7401)
    }
}
