package com.mobiinfer.demo

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.decision.ChatRecovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatRecoveryCardTest {
    @Test
    fun bindsOnlyToMatchingFailureAndClearsOnReuse() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.Theme_MiniCPMVdemo)
            val adapter = ChatAdapter(MarkdownRenderer.create(context))
            val view = LayoutInflater.from(context).inflate(R.layout.item_tool_call, FrameLayout(context), false)
            val holder = adapter.ToolCallViewHolder(view)
            val hint = ChatRecovery.Suggestion(
                "chat", "run", "call", "fetch_url", AppEvent.Failure.TIMEOUT, 2, ChatRecovery.Action.PASTE_TEXT,
            )
            val row = ChatMessage.ToolCall(7L, "call", "fetch_url", "{}", isError = true, result = "Timeout")
            val clicks = mutableListOf<ChatAdapter.RecoveryClick>()
            adapter.onRecovery = { item, click ->
                assertTrue(item === hint)
                clicks += click
            }
            adapter.showRecovery(7L, hint)
            holder.bind(row)
            val title = view.findViewById<TextView>(R.id.recovery_heading)
            assertEquals(context.getString(R.string.recovery_paste), title.text.toString())
            for (id in listOf(R.id.recovery_why, R.id.recovery_accept, R.id.recovery_dismiss)) {
                assertTrue(view.findViewById<View>(id).performClick())
            }
            assertEquals(listOf(ChatAdapter.RecoveryClick.WHY, ChatAdapter.RecoveryClick.OPEN, ChatAdapter.RecoveryClick.DISMISS), clicks)
            fun visible() = (title.parent.parent as View).visibility == View.VISIBLE
            holder.bind(row.copy(id = 9L))
            assertTrue(!visible())
            holder.bind(row)
            assertTrue(visible())
            adapter.showRecovery(null, null)
            holder.bind(row)
            assertTrue(!visible())
        }
    }
}
