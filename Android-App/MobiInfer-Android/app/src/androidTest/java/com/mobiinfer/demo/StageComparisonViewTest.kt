package com.mobiinfer.demo

import android.view.ContextThemeWrapper
import android.view.View
import android.widget.RadioGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobiinfer.demo.agent.ui.StageComparison
import com.mobiinfer.demo.monitor.ComparisonPane
import com.mobiinfer.demo.monitor.StagePane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StageComparisonViewTest {
    @Test fun selectUpdateReplaceAndClose() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.Theme_MiniCPMVdemo)
            val stage = StagePane(context)
            val scope = CoroutineScope(Dispatchers.Main.immediate)
            var requests = 0
            var latest = ComparisonPane.Reply("a", 1, "Train £10. Bus £5.")
            val draft = mutableListOf<String>()
            val generator = StageComparison(
                { it == StageComparison.Action.UPDATE }, { true },
                { requests++; "Taxi | £12\nBike | £6" }, { "Train | £10\nBus | £5" },
            )
            val panel = ComparisonPane(stage, scope, generator, { latest }, { draft += it })
            try {
                panel.open()
                assertTrue(stage.showingPanel)
                val group = stage.findViewById<RadioGroup>(R.id.stage_options)
                val add = stage.findViewById<View>(R.id.stage_draft)
                assertEquals(2, group.childCount)
                assertFalse(add.isEnabled)
                group.getChildAt(1).performClick()
                assertTrue(draft.isEmpty())
                assertTrue(add.isEnabled)
                add.performClick()
                assertEquals(listOf("Bus"), draft)
                assertFalse(add.isEnabled)
                group.getChildAt(0).performClick()
                latest = ComparisonPane.Reply("a", 2, "Taxi £12. Bike £6.")
                panel.refresh()
                assertFalse(add.isEnabled)
                stage.findViewById<View>(R.id.stage_update).performClick()
                assertEquals(1, requests)
                assertFalse(add.isEnabled)
                group.getChildAt(0).performClick()
                add.performClick()
                assertEquals(listOf("Bus", "Taxi"), draft)
                panel.close()
                assertFalse(stage.showingPanel)
                assertEquals(0, stage.panelSlot.childCount)
            } finally {
                scope.cancel()
            }
        }
    }
}
