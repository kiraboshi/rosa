package com.mobiinfer.demo.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select

/**
 * The question the agent has open right now. It is answered from the screen,
 * as before; and text the user types while it is open is taken as the answer
 * too, since that is what somebody who starts typing instead of tapping a
 * button means, and it saves the run from waiting on a dialog nobody is
 * looking at.
 *
 * One question at a time; the tool that asks is sequential already.
 */
class OpenQuestions {

    private sealed class Outcome {
        class FromScreen(val answer: String?) : Outcome()
        class Typed(val text: String) : Outcome()
    }

    private val lock = Any()
    private var waiting: CompletableDeferred<String?>? = null

    /** True when a question is open and [text] was given to it as its answer. */
    fun answer(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return synchronized(lock) { waiting?.complete(trimmed) == true }
    }

    /**
     * Asks [question] through [askScreen], which shows it and returns the
     * answer or null when it was dismissed; a text typed meanwhile answers
     * first, and [dismissScreen] then closes what was shown.
     */
    suspend fun ask(askScreen: suspend () -> String?, dismissScreen: () -> Unit = {}): String? {
        val typed = CompletableDeferred<String?>()
        synchronized(lock) { waiting = typed }
        return try {
            coroutineScope {
                val fromScreen = async { askScreen() }
                val typedToo = async { typed.await() }
                val outcome = select<Outcome> {
                    fromScreen.onAwait {
                        // Under the lock, so a text arriving after this is not swallowed as an answer.
                        synchronized(lock) { waiting = null }
                        Outcome.FromScreen(it)
                    }
                    typedToo.onAwait { Outcome.Typed(it.orEmpty()) }
                }
                if (outcome is Outcome.Typed && !fromScreen.isCompleted) dismissScreen()
                fromScreen.cancel()
                typedToo.cancel()
                when (outcome) {
                    is Outcome.FromScreen -> outcome.answer
                    is Outcome.Typed -> outcome.text
                }
            }
        } finally {
            synchronized(lock) { if (waiting === typed) waiting = null }
        }
    }
}
