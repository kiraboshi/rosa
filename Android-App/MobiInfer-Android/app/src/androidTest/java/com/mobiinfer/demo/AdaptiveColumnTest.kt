package com.mobiinfer.demo

import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AdaptiveColumnTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun phoneOrientationRemainsPortrait() {
        val context = instrumentation.targetContext
        for (activity in listOf(MainActivity::class.java, ModelManagerActivity::class.java,
                                TtsActivity::class.java, ImageViewerActivity::class.java)) {
            val info = context.packageManager.getActivityInfo(ComponentName(context, activity), 0)
            assertEquals(activity.name, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, info.screenOrientation)
        }
    }

    @Test
    fun resizePreservesChatAndResetsBothColumns() {
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.Theme_MiniCPMVdemo)
            val inflater = LayoutInflater.from(context)
            val chat = inflater.inflate(R.layout.activity_main, null)
            val settings = inflater.inflate(R.layout.activity_model_manager, null)
            val main = chat.findViewById<AdaptiveColumnLayout>(R.id.main_column)
            val manager = settings.findViewById<AdaptiveColumnLayout>(R.id.model_manager_column)
            main.maxWidthDp = 640
            manager.maxWidthDp = 720
            val editor = chat.findViewById<EditText>(R.id.et_input)
            editor.setText("unsent")
            val input = chat.findViewById<View>(R.id.card_input_bar)
            val initialPadding = input.paddingLeft
            val density = context.resources.displayMetrics.density
            val smallest = context.resources.configuration.smallestScreenWidthDp
            fun px(dp: Int) = (dp * density).roundToInt()
            fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec(value, View.MeasureSpec.EXACTLY)
            // Only the chat's column makes room for the stage, and only on a screen wide enough for both.
            main.roomForStage = true
            for ((w, h) in listOf(360 to 800, 960 to 680, 760 to 520, 320 to 480, 412 to 820)) {
                val width = px(w)
                for (root in listOf(chat, settings)) {
                    root.measure(exact(width), exact(px(h)))
                    root.layout(0, 0, width, px(h))
                }
                // With a stage beside it the chat column may be 720 dp wide, and is centred in what the stage leaves.
                val stage = px(AdaptiveColumnLayout.stageWidthDp(w, smallest))
                val cap = px(if (stage > 0) AdaptiveColumnLayout.WIDE_MAX_WIDTH_DP else 640)
                val expected = ((width - stage - cap) / 2).coerceAtLeast(0)
                assertEquals(expected, main.paddingLeft)
                assertEquals(expected + stage, main.paddingRight)
                // A settings screen stays a centred column, whatever the screen is.
                val centred = ((width - px(720)) / 2).coerceAtLeast(0)
                assertEquals(centred, manager.paddingLeft)
                assertEquals(centred, manager.paddingRight)
                assertEquals(initialPadding, input.paddingLeft)
                assertEquals(input.width, chat.findViewById<View>(R.id.recycler_chat).width)
                assertEquals(input.width, chat.findViewById<View>(R.id.appBarLayout).width)
                assertEquals(width, chat.findViewById<View>(R.id.chat_root).width)
                assertEquals("unsent", editor.text.toString())
                assertTrue(editor.width > 0)
                assertTrue(input.bottom <= px(h))
            }
        }
    }
}
