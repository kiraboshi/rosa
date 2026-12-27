package com.mobiinfer.demo

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobiinfer.demo.agent.decision.ReplyChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReplyChoicesViewTest {
    @Test fun completedAnswerShowsOnlyItsOwnChoices() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.Theme_MiniCPMVdemo)
            val adapter = ChatAdapter(MarkdownRenderer.create(context), MarkdownRenderer.createStreaming(context))
            val row = LayoutInflater.from(context).inflate(R.layout.item_ai_message, null)
            val holder = adapter.AiMessageViewHolder(row)
            val group = row.findViewById<ViewGroup>(R.id.reply_choices)
            val answer = ChatMessage.AiMessage(8L, "Would you prefer coffee or tea?")
            val offer = requireNotNull(ReplyChoices.extract("chat", answer.text))
            val clicks = mutableListOf<String>()
            adapter.onReplyChoice = { item, choice ->
                assertTrue(item === offer)
                clicks += choice
            }
            adapter.showReplyChoices(answer.id, offer)
            holder.bind(answer.copy(isGenerating = true))
            assertEquals(View.GONE, group.visibility)
            holder.bind(answer)
            assertEquals(View.VISIBLE, group.visibility)
            assertEquals(2, group.childCount)
            assertEquals("coffee", (group.getChildAt(0) as TextView).text.toString())
            assertTrue(group.getChildAt(1).performClick())
            assertEquals(listOf("tea"), clicks)
            holder.bind(answer.copy(id = 9L))
            assertEquals(View.GONE, group.visibility)
            assertEquals(0, group.childCount)
            adapter.showReplyChoices(null, null)
            holder.bind(answer)
            assertEquals(View.GONE, group.visibility)
        }
    }
}
