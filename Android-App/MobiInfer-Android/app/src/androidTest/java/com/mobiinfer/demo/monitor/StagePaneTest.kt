package com.mobiinfer.demo.monitor

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobiinfer.demo.LlamaState
import com.mobiinfer.demo.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The stage beside the chat, as a view: it inflates, it draws, and it makes room for a panel. */
@RunWith(AndroidJUnit4::class)
class StagePaneTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val pill = EnginePill(
        EnginePill.Words(
            idle = "idle", loading = "loading", generating = "generating", error = "error", unloading = "unloading",
            kvInRam = "KV in RAM",
            rate = { "$it t/s" }, reading = { a, b -> "reading $a / $b" }, cached = { "$it cached" },
            context = { a, b -> "ctx $a/$b" }, experts = { "NPU cache $it" }, window = { a, b -> "window $a/$b" },
            cacheOnFlash = { "KV $it on flash" }, cacheTrimmed = { "KV trimmed $it" }, free = { "$it free" },
            thermal = { "$it °C headroom" }, lastCall = { n, s -> "last $n tok · $s t/s" }, firstToken = { "first token $it" },
            npu = { "NPU $it" }, online = { "online · $it" },
        ),
    )

    @Test
    fun theStageDrawsTheFiguresAndMakesRoomForAPanel() {
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.Theme_MiniCPMVdemo)
            // Inflated the way the chat screen is, so the stage is the view the screen will find.
            val chat = LayoutInflater.from(context).inflate(com.mobiinfer.demo.R.layout.activity_main, null)
            val pane = chat.findViewById<StagePane>(R.id.stage_pane)
            val live = pane.findViewById<View>(R.id.layout_stage_live_all)

            // Nothing known yet: the figure of the moment, and a line that says there is no run.
            pane.render(EnginePill.Facts(state = LlamaState.ModelReady, decode = DecodeMeter.Reading.NONE, prefill = null), pill, emptyList(), emptyList())
            assertEquals("idle", pane.findViewById<android.widget.TextView>(R.id.tv_stage_state).text.toString())
            assertEquals(1, pane.findViewById<android.widget.LinearLayout>(R.id.layout_stage_run).childCount)
            assertEquals(View.VISIBLE, live.visibility)
            assertEquals(View.GONE, pane.panelSlot.visibility)
            assertFalse(pane.showingPanel)

            // Every figure there is, one to a line.
            val facts = EnginePill.Facts(state = LlamaState.ModelReady, decode = DecodeMeter.Reading.NONE, prefill = null, contextSize = 65_536, npu = "v81")
            pane.render(facts, pill, StagePane.steps(null), emptyList())
            assertEquals(2, pane.findViewById<android.widget.LinearLayout>(R.id.layout_stage_live).childCount)

            // A panel takes the whole stage; going back gives the figures their place again.
            pane.showPanel("render_ui")
            assertTrue(pane.showingPanel)
            assertEquals(View.GONE, live.visibility)
            assertEquals(View.VISIBLE, pane.panelSlot.visibility)
            assertEquals("render_ui", pane.findViewById<android.widget.TextView>(R.id.tv_stage_panel).text.toString())
            pane.hidePanel()
            assertFalse(pane.showingPanel)
            assertEquals(View.VISIBLE, live.visibility)
        }
    }
}
