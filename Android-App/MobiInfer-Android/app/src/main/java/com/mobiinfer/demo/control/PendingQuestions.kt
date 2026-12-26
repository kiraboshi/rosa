package com.mobiinfer.demo.control

import android.view.View
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The questions the agent has put to the user and nobody has answered yet,
 * here for the control endpoint to list and, with the token, to answer. Each
 * is asked exactly as before: a dialog on the chat screen or a card in the
 * bubble, through the guard. What is added is that the asker also opens it
 * here, and closes it when it is answered, however it is answered.
 *
 * An answer from outside goes through the same continuation the dialog's own
 * button uses, so the guard hears one answer and the dialog comes down. What
 * cannot be answered from here is not listed: Android's own permission
 * dialogs belong to the phone.
 */
internal object PendingQuestions {

    class Question internal constructor(
        val id: String,
        val kind: String,
        val title: String,
        val lines: List<Pair<String, String>>,
        /** How each answer is spelled to a caller, in the dialog's own order. */
        val choices: List<String>,
        /** True when any text is an answer, as with a question that offers no options. */
        val freeText: Boolean,
        val capability: String?,
        /** What an approval would change: the rule, plugin or prompt, whole. */
        val detail: String?,
        val atMs: Long,
        internal val settle: (choice: String) -> Boolean,
        /** The window the question is shown in; the view tree leaves it out, since it is answered here and not tapped. */
        internal val window: View?,
    )

    /**
     * What a question is, and what each answer spelled to a caller means to
     * the asker. [choices] pairs the spelling with the value the dialog's own
     * button resolves with.
     */
    class Describe<T : Any>(
        val kind: String,
        val title: String,
        val lines: List<Pair<String, String>>,
        val choices: List<Pair<String, T>>,
        val capability: String? = null,
        val detail: String? = null,
        val freeText: Boolean = false,
    ) {
        internal fun valueOf(choice: String): T? =
            choices.firstOrNull { it.first == choice }?.second ?: if (freeText) {
                @Suppress("UNCHECKED_CAST")
                choice as T
            } else {
                null
            }

        companion object {
            const val CAPABILITY = "capability"
            const val CONFIRM = "confirm"
            const val CONFIRM_ALLOWING = "confirm_allowing"
            const val APPROVE = "approve"
            const val ASK = "ask"

            const val YES = "yes"
            const val NO = "no"
            const val ONCE = "once"
            const val ALWAYS = "always"

            /** A question whose answer is whatever the user writes. */
            fun free(title: String, lines: List<Pair<String, String>>) =
                Describe<String>(ASK, title, lines, emptyList(), freeText = true)
        }
    }

    enum class Answer { OK, NO_SUCH, CLOSED, BAD_CHOICE }

    private val lock = Any()
    private val open = ArrayList<Question>()
    private val nextId = AtomicInteger(1)
    private val changes = AtomicLong(0L)

    /** Rises whenever a question was opened or closed. */
    val version: Long get() = changes.get()

    /** The open questions, the oldest first. */
    val current: List<Question>
        get() = synchronized(lock) { open.toList() }

    fun find(id: String): Question? = synchronized(lock) { open.firstOrNull { it.id == id } }

    /** The windows the open questions are shown in. */
    fun windows(): List<View> = synchronized(lock) { open.mapNotNull { it.window } }

    /**
     * Opens a question. [settle] is what the dialog's own button calls with
     * its answer; it may be called from any thread, and only once, since the
     * asker settles each question once however it is answered.
     */
    fun <T : Any> open(describe: Describe<T>, settle: (T?) -> Unit, window: View?): Question {
        val question = Question(
            id = "q${nextId.getAndIncrement()}",
            kind = describe.kind,
            title = describe.title,
            lines = describe.lines,
            choices = describe.choices.map { it.first },
            freeText = describe.freeText,
            capability = describe.capability,
            detail = describe.detail,
            atMs = System.currentTimeMillis(),
            settle = settled@{ choice ->
                val value = describe.valueOf(choice) ?: return@settled false
                settle(value)
                true
            },
            window = window,
        )
        synchronized(lock) {
            open += question
            changes.incrementAndGet()
        }
        return question
    }

    /** Closes a question, whether it was answered, dismissed, or the run it belonged to was stopped. */
    fun close(question: Question?) {
        if (question == null) return
        synchronized(lock) {
            if (open.remove(question)) changes.incrementAndGet()
        }
    }

    /** Answers [question] with [choice] as its dialog's own button would; the asker closes it. */
    fun answer(question: Question, choice: String): Answer {
        if (!question.freeText && choice !in question.choices) return Answer.BAD_CHOICE
        val stillOpen = synchronized(lock) { question in open }
        // Not under the lock: settling wakes the asker, which closes the question itself.
        if (!stillOpen) return Answer.CLOSED
        return if (question.settle(choice)) Answer.OK else Answer.BAD_CHOICE
    }
}
