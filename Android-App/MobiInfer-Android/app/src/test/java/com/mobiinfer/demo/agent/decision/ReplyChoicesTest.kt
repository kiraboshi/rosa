package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AppEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ReplyChoicesTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private var enabled = true
    private val inputs = mutableListOf<String>()
    private val accept = Verdict.Decided("choice", 0.92, "")
    private var judge: suspend () -> Verdict = { accept }
    private val choices = ReplyChoices(scope, Classifier { rule, events ->
        assertEquals(DecisionStore.LOCAL, rule.classifier)
        assertTrue(rule.actions.isEmpty())
        val event = events.single() as AppEvent.ReplyFinished
        assertNull(event.conversation)
        inputs += event.text
        judge()
    }, { enabled })
    private val train = "Would you prefer the earlier arrival or the cheaper fare?"

    @After fun finish() = scope.cancel()

    @Test fun readsOnlyTheClosingOfferEvenOnLongReplies() {
        choices.submit("chat", "<think>private</think>" + "Internal notes. ".repeat(1000) + train)
        assertEquals(listOf("$train\nIs the user being offered a choice?"), inputs)
        val item = requireNotNull(choices.offer.value)
        assertEquals(listOf("the earlier arrival", "the cheaper fare"), item.options)
        assertEquals("chat", item.conversation)
        assertTrue(choices.consume(item))
        assertFalse(choices.consume(item))
        assertNull(choices.offer.value)
    }

    @Test fun staysGroundedInTheClosingParagraph() {
        fun check(text: String, vararg expected: String) {
            choices.submit("chat", text)
            assertEquals(text, expected.toList(), choices.offer.value?.options)
        }
        check("Pick one: **Red**, **Blue**, or **Green**.", "Red", "Blue", "Green")
        check("Boat or train?", "Boat", "train")
        check("If you’d like, I can look for hotels\nor compare train fares.", "look for hotels", "compare train fares")
        check("Choose between the scenic route and the express.", "the scenic route", "the express")
        check("I can summarize it or translate it. Which would you prefer?", "summarize it", "translate it")
        check("Which one?\n1. A short summary\n2. A table\n3. A chart\n4. Raw data", "A short summary", "A table", "A chart", "Raw data")
        check("- **Morning**\n- **Evening**\nWhich works better?", "Morning", "Evening")
        check("Möchtest du Tee oder Kaffee?", "Tee", "Kaffee")
        check("你想要摘要还是全文？", "摘要", "全文")
        check("我可以翻譯或者摘要。", "翻譯", "摘要")
    }

    @Test fun keepsCommasInsideAlternatives() {
        choices.submit("chat", "Would you prefer a short, simple summary or a detailed, technical explanation?")
        assertEquals(listOf("a short, simple summary", "a detailed, technical explanation"), choices.offer.value?.options)
        choices.submit("chat", "Choose between 1,000 miles and 2,000 miles.")
        assertEquals(listOf("1,000 miles", "2,000 miles"), choices.offer.value?.options)
        choices.submit("chat", "Choose 1,000 miles, 2,000 miles, or 3,000 miles.")
        assertEquals(listOf("1,000 miles", "2,000 miles", "3,000 miles"), choices.offer.value?.options)
    }

    @Test fun skipsUnrelatedIncompleteOrUnsafeEndingsWithoutLoadingAModel() {
        for (text in listOf(
            " ", "How can I help?", "$train\n\nThanks for reading.", "Tea or coffee is included.",
            "Would you like tea or Tea?", "Choose A, B, C, D, or E.",
            "Pick one:\n- Tea", "Here are examples:\n- Red\n- Blue",
            "Would you like /clear or /reset?", "Would you like [a](https://example.org) or [b](url)?",
            "Would you like `a` or `b`?", "<think>$train", "<think>$train</think>",
            "```text\n$train\n```", "> $train", "Choose one:\n- " + "x".repeat(100) + "\n- Y",
        )) {
            choices.submit("chat", text)
            assertNull(text, choices.offer.value)
        }
        choices.submit(null, train)
        enabled = false
        choices.submit("chat", train)
        assertTrue(inputs.toString(), inputs.isEmpty())
    }

    @Test fun ambiguousCapabilitiesUseANeutralCueAndCanBeDeclined() {
        judge = { Verdict.Decided("none", 0.99, "") }
        val fact = "I can work online or offline."
        choices.submit("chat", fact)
        assertEquals(listOf("$fact\nLabel:"), inputs)
        assertNull(choices.offer.value)
        judge = { accept }
        choices.submit("chat", "I can draw a map or list the stops.")
        assertEquals(listOf("draw a map", "list the stops"), choices.offer.value?.options)
    }

    @Test fun onlyAConfidentLocalChoiceCanShow() {
        for (verdict in listOf(Verdict.None("unavailable"), Verdict.Decided("choice", 0.79, ""),
            Verdict.Decided("none", 1.0, ""), Verdict.Decided("send", 1.0, ""))) {
            judge = { verdict }
            choices.submit("chat", train)
            assertNull(choices.offer.value)
        }
        judge = { error("model unloaded") }
        choices.submit("chat", train)
        assertNull(choices.offer.value)
    }

    @Test fun lateDecisionsAndOldButtonsCannotAffectTheNextReply() = runBlocking {
        for (action in listOf("replace", "cancel", "disable")) {
            enabled = true
            judge = { accept }
            choices.submit("chat", train)
            val old = requireNotNull(choices.offer.value)
            val wait = CompletableDeferred<Unit>()
            judge = {
                withContext(NonCancellable) { wait.await() }
                accept
            }
            choices.submit("chat", train)
            when (action) {
                "replace" -> {
                    judge = { accept }
                    choices.submit("other", "Train or bus?")
                }
                "cancel" -> choices.invalidate()
                "disable" -> enabled = false
            }
            wait.complete(Unit)
            assertFalse(choices.consume(old))
            assertEquals(if (action == "replace") "other" else null, choices.offer.value?.conversation)
        }
    }
}
