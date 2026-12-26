package com.mobiinfer.demo

import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButtonToggleGroup
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DoryLoopSettingsTest {
    @Test fun loopChoicePersistsOnRecreation() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Select Dory first", LlamaEngine.getSelectedModel(app).isLoopedRecurrent)
        val initial = ModelPrefsStore.getDory2NumLoops(app)
        val choice = if (initial == 4) 2 else 4
        val button = if (choice == 4) R.id.dory_loop_4 else R.id.dory_loop_2
        try {
            ActivityScenario.launch(ModelManagerActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.row_dory_loops).visibility)
                    activity.findViewById<View>(button).performClick()
                    val group = activity.findViewById<MaterialButtonToggleGroup>(R.id.dory_loop_choices)
                    assertEquals(button, group.checkedButtonId)
                    assertEquals(choice, ModelPrefsStore.getDory2NumLoops(app))
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    val group = activity.findViewById<MaterialButtonToggleGroup>(R.id.dory_loop_choices)
                    assertEquals(button, group.checkedButtonId)
                    for (index in 0 until group.childCount) {
                        group.getChildAt(index).performClick()
                        assertEquals(index + 1, ModelPrefsStore.getDory2NumLoops(app))
                    }
                }
            }
        } finally {
            ModelPrefsStore.setDory2NumLoops(app, initial)
        }
    }
}
