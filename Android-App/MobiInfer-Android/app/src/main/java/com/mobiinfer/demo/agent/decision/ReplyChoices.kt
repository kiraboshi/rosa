package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AppEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One transient set of replies. The classifier can only approve or decline
 * options copied from the visible answer. It cannot write a user message. */
internal class ReplyChoices(
    private val scope: CoroutineScope,
    private val local: Classifier,
    private val enabled: () -> Boolean,
) {
    data class Offer(val conversation: String, val ending: String, val options: List<String>) {
        fun matches(text: String): Boolean = this == extract(conversation, text)
    }

    private val shown = MutableStateFlow<Offer?>(null)
    val offer = shown.asStateFlow()
    private var pending: Offer? = null
    private var job: Job? = null

    @Synchronized
    fun submit(conversation: String?, answer: String) {
        invalidate()
        if (conversation == null || !enabled()) return
        val item = extract(conversation, answer) ?: return
        pending = item
        job = scope.launch {
            val verdict = try {
                withTimeoutOrNull(DecisionEngine.CLASSIFY_TIMEOUT_MS) {
                    // "I can …" may just describe a capability. A leading question
                    // about offers biases the classifier on those statements.
                    val cue = if (capability.containsMatchIn(item.ending)) "Label:" else RULE.description
                    val input = AppEvent.ReplyFinished(item.ending + "\n" + cue, null, false)
                    local.judge(RULE, listOf(input))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } as? Verdict.Decided ?: return@launch
            if (verdict.label != "choice" || !verdict.isSureEnough(RULE.confidence)) return@launch
            synchronized(this@ReplyChoices) {
                if (pending === item && enabled()) shown.value = item
            }
        }
    }

    @Synchronized
    fun consume(item: Offer): Boolean {
        if (shown.value !== item) return false
        invalidate()
        return enabled()
    }

    @Synchronized
    fun invalidate() {
        pending = null
        job?.cancel()
        job = null
        shown.value = null
    }

    companion object {
        const val KEY = "agent_reply_choices"
        private const val WINDOW = 640
        private val RULE = DecisionStore.Rule(
            name = "reply-choices",
            description = "Is the user being offered a choice?",
            on = listOf(AppEvent.KIND_REPLY),
            filter = null,
            labels = listOf("choice", "none"),
            confidence = 0.8,
            classifier = DecisionStore.LOCAL,
            actions = emptyMap(),
            guidance = """
                choice: the assistant asks the user to choose or offers different next steps.
                none: facts, examples, or no choice for the user.
                The bus runs on Monday or Friday. -> {"label":"none","confidence":0.98}
                Would you like a map or directions? -> {"label":"choice","confidence":0.98}
                I can make a list or draw a diagram. -> {"label":"choice","confidence":0.95}
            """.trimIndent(),
        )

        // Parsing vocabulary for model output, independent of the app's display language.
        private const val ZH_PROMPT = "你想要?|您想要?|你更喜欢|你更喜歡|请选择|請選擇"
        private const val ZH_CAPABILITY = "我可以"
        private const val ZH_OR = "还是|還是|或者"
        private const val ZH_QUESTION = "选择|選擇|哪个|哪個|哪种|哪種"
        private val sentence = Regex("""(?<=[.!?])\s+|(?<=[。！？])""")
        private const val CAPABILITY = """(?:I|we) (?:can|could)|ich kann|$ZH_CAPABILITY"""
        private val capability = Regex("""^(?:$CAPABILITY)(?![a-z])""", RegexOption.IGNORE_CASE)
        private val prompt = Regex(
            """^(?:if you(?:['’]d like| want| like),?\s+)?""" +
                """(?:(?:would|do) you (?:prefer|like|want)(?: me to)?|would you rather|""" +
                """(?:should|shall|can) (?:I|we)|$CAPABILITY|""" +
                """(?:please )?(?:choose|pick|select)(?: one)?|which (?:one|option|would you (?:prefer|like))|""" +
                """möchtest du|möchten Sie|soll ich|wähle|$ZH_PROMPT)""" +
                """(?:\s+|[,:：，]\s*|(?<=[\u3400-\u9fff]))""",
            RegexOption.IGNORE_CASE,
        )
        private val bullet = Regex("""^(?:[-*•]\s+|(?:\d{1,2}[.)、]|[A-D][.)])\s*)(.+)$""")
        private val or = Regex("""\s+(?:or|oder)\s+|$ZH_OR""", RegexOption.IGNORE_CASE)
        private val comma = Regex(""",\s+|[，、]\s*""")
        private val between = Regex("""^between\s+(.+?)\s+and\s+(.+)$""", RegexOption.IGNORE_CASE)
        private val softWrap = Regex("""\s*\n\s*""")
        private val question = Regex("""(?:which|choose|pick|prefer|möchtest|welche|$ZH_QUESTION)""", RegexOption.IGNORE_CASE)

        /** Work from the end of the full reply, before the general event stream cuts its prefix.
         * Never promote examples in code, hidden reasoning, links or quoted material. */
        internal fun extract(conversation: String, answer: String): Offer? {
            val visible = answer.substringAfterLast("</think>").trimEnd()
            if ("<think>" in visible || visible.isEmpty()) return null
            val tail = visible.takeLast(WINDOW).replace("\r\n", "\n")
            if (tail.contains("```") || "~~~" in tail) return null
            val lines = tail.lines().map(String::trim).filter(String::isNotEmpty)
            val last = lines.last()
            if (last.startsWith('>')) return null
            val followUp = last.endsWith('?') || last.endsWith('？')
            val listEnd = if (followUp && question.containsMatchIn(last)) lines.dropLast(1) else lines
            val rows = listEnd.takeLastWhile { bullet.matches(it) }
            val ending: String
            val parts: List<String>
            if (rows.isNotEmpty()) {
                if (rows.size !in 2..4) return null
                val intro = listEnd.getOrNull(listEnd.size - rows.size - 1).orEmpty()
                val invited = prompt.containsMatchIn(intro) || question.containsMatchIn(intro)
                if (!invited && listEnd.size == lines.size) return null
                val start = listEnd.size - rows.size - if (invited) 1 else 0
                ending = lines.drop(start).joinToString("\n")
                parts = rows.map { bullet.matchEntire(it)!!.groupValues[1] }
            } else {
                val paragraph = tail.substringAfterLast("\n\n").trim().replace(softWrap, " ")
                val sentences = paragraph.split(sentence).filter(String::isNotBlank)
                val final = sentences.lastOrNull() ?: return null
                val previous = sentences.dropLast(1).lastOrNull() ?: lines.dropLast(1).lastOrNull()
                val offer = if (followUp && !or.containsMatchIn(final) && question.containsMatchIn(final)) {
                    previous ?: return null
                } else final
                val clean = offer.replace("**", "").trimEnd('?', '？', '.', '。', '!')
                val lead = prompt.find(clean)
                if (lead == null && (!followUp || offer != final || clean.length > 85)) return null
                val body = clean.drop(lead?.value?.length ?: 0).trimStart(' ', ':', '：')
                val alternatives = between.matchEntire(body)?.groupValues?.drop(1) ?: body.split(or)
                if (alternatives.size < 2 || lead == null && alternatives.first().count { it == ' ' } > 2) return null
                // Only expand a comma list with a serial comma before "or".
                // In "a short, simple summary or a detailed report" the comma belongs to the option.
                parts = if (alternatives.size == 2 && alternatives.first().lastOrNull() in listOf(',', '，', '、')) {
                    alternatives.first().dropLast(1).split(comma) + alternatives.last()
                } else alternatives
                ending = if (offer == final) final else "$offer $final"
            }
            if (parts.size !in 2..4 || ending.length > WINDOW || ending.any { it in "`<>[]{}" } ||
                "://" in ending || "~~~" in ending) return null
            val options = parts.map { it.trim().removeSurrounding("**").trim() }
            if (options.any { it.length !in 1..64 || it.none(Char::isLetterOrDigit) || it.startsWith('/') } ||
                options.distinctBy { it.lowercase() }.size != options.size) return null
            return Offer(conversation, ending, options)
        }
    }
}
