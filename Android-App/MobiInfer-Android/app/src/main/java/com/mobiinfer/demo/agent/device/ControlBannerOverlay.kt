package com.mobiinfer.demo.agent.device

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.mobiinfer.demo.MainActivity
import com.mobiinfer.demo.R
import com.mobiinfer.demo.agent.AgentRuntimeProvider

/**
 * The mark that stays on screen while the agent operates the phone, with a
 * Stop that ends the run at once. Without the "appear on top" grant an
 * ongoing notification stands in for it, and without notifications too there
 * is no mark, so the tools that operate the phone refuse to run.
 *
 * The mark is two windows, because a window either takes touches or does
 * not: the label takes none, so touches meant for what is under it, the
 * agent's own included, go through to it; the Stop beside it takes its own.
 *
 * The mark is kept a moment after the last action, so that it does not blink
 * between one step of a task and the next.
 */
class ControlBannerOverlay(private val context: Context) : ControlBanner() {

    init {
        instance = this
    }

    private val main = Handler(Looper.getMainLooper())

    /** The label while it is on screen; the main thread only. */
    private var label: View? = null

    /** The Stop beside the label; the main thread only. */
    private var stop: View? = null

    /** True while the notification stands in for the mark; the main thread only. */
    private var notified = false

    @Volatile
    private var wanted = false

    private val hideLater = Runnable { if (!wanted) hideNow() }

    override val available: Boolean
        get() = Settings.canDrawOverlays(context) || NotificationManagerCompat.from(context).areNotificationsEnabled()

    override fun show() {
        wanted = true
        main.removeCallbacks(hideLater)
        main.post { if (wanted && label == null && !notified) showNow() }
    }

    override fun hide() {
        wanted = false
        main.removeCallbacks(hideLater)
        main.postDelayed(hideLater, LINGER_MILLIS)
    }

    private fun showNow() {
        if (Settings.canDrawOverlays(context) && addLabel()) return
        notifyMark()
    }

    private fun hideNow() {
        main.removeCallbacks(hideLater)
        label?.let { view -> runCatching { windowManager().removeView(view) } }
        stop?.let { view -> runCatching { windowManager().removeView(view) } }
        label = null
        stop = null
        if (notified) {
            runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
            notified = false
        }
    }

    /** Puts the label on screen; false when the phone would not have it. */
    private fun addLabel(): Boolean {
        val density = context.resources.displayMetrics.density
        val view = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_agent_control_banner)
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
            elevation = 6f * density
            // The agent's own reading of the screen leaves the mark out.
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        view.addView(
            TextView(context).apply {
                text = context.getString(R.string.agent_control_text)
                setTextColor(Color.WHITE)
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        val params = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            overlayType(),
            // No touch at all: what is under the label, the agent's own taps included, gets them.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(4)
            setTitle(LABEL_TITLE)
        }
        try {
            windowManager().addView(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "The control mark could not be shown: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        label = view
        // The Stop goes beside the label, which has its width only once laid out.
        view.viewTreeObserver.addOnGlobalLayoutListener(
            object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    if (view.width == 0) return
                    runCatching { view.viewTreeObserver.removeOnGlobalLayoutListener(this) }
                    if (label === view) addStop(view)
                }
            },
        )
        return true
    }

    /** The Stop, a window of its own to the right of [beside], taking touches in its own bounds alone. */
    private fun addStop(beside: View) {
        if (stop != null) return
        val density = context.resources.displayMetrics.density
        val button = TextView(context).apply {
            text = context.getString(R.string.agent_control_stop)
            setTextColor(Color.parseColor("#FFFFB4AB"))
            typeface = Typeface.DEFAULT_BOLD
            textSize = 14f
            setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
            setBackgroundResource(R.drawable.bg_agent_control_banner)
            elevation = 6f * density
            contentDescription = context.getString(R.string.agent_control_stop)
            setOnClickListener { stopped() }
        }
        val besideX = (beside.layoutParams as? WindowManager.LayoutParams)?.x ?: dp(8)
        val besideY = (beside.layoutParams as? WindowManager.LayoutParams)?.y ?: dp(4)
        val params = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = besideX + beside.width + dp(6)
            y = besideY
            setTitle(STOP_TITLE)
        }
        try {
            windowManager().addView(button, params)
            stop = button
        } catch (e: Exception) {
            // The label stays; the run can still be stopped from the chat.
            Log.w(TAG, "The mark's Stop could not be shown: ${e.javaClass.simpleName}")
        }
    }

    private fun notifyMark() {
        try {
            val manager = NotificationManagerCompat.from(context)
            manager.createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName(context.getString(R.string.agent_control_channel))
                    .setShowBadge(false)
                    .build(),
            )
            val stop = PendingIntent.getBroadcast(
                context,
                REQUEST_STOP,
                Intent(context, AgentStopReceiver::class.java).setAction(AgentStopReceiver.ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val open = PendingIntent.getActivity(
                context,
                REQUEST_OPEN,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(context.getString(R.string.agent_control_text))
                .setContentText(context.getString(R.string.agent_control_notification_hint))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(open)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, context.getString(R.string.agent_control_stop), stop)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
            notified = true
        } catch (e: Exception) {
            // Notifications were switched off while the agent was at work: the mark is simply not there.
            Log.w(TAG, "The control notification could not be shown: ${e.javaClass.simpleName}")
            notified = false
        }
    }

    /** Stop was pressed: the mark goes at once, and the run with it. */
    private fun stopped() {
        hideNow()
        AgentRuntimeProvider.peek()?.abort()
    }

    @Suppress("DEPRECATION")
    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    private fun windowManager(): WindowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    companion object {
        private const val TAG = "MobiInferControl"
        const val CHANNEL_ID = "agent_control"
        const val NOTIFICATION_ID = 0xA9_40
        private const val LABEL_TITLE = "MobiInferAgentControl"
        private const val STOP_TITLE = "MobiInferAgentControlStop"
        private const val REQUEST_STOP = 120
        private const val REQUEST_OPEN = 121
        private const val LINGER_MILLIS = 2500L

        /** The one mark of the process, if it was made. */
        @Volatile
        private var instance: ControlBannerOverlay? = null

        /** What the Stop of the mark and of its notification do: the mark goes at once, and the run with it. */
        fun stop() = instance?.let {
            it.wanted = false
            it.main.post { it.stopped() }
        }
    }
}
