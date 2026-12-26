package com.mobiinfer.demo.agent.device

/** The screen's side of the guard: it asks the user, and it asks Android. */
interface AccessPrompter {

    /** How an exact confirmation went: yes, no, or yes and the same again without asking. */
    enum class Always { YES, NO, ALWAYS }
    enum class Answer { ALWAYS, ONCE, NO }

    /** Asks whether the agent may use [capability]; null when nobody answered. */
    suspend fun ask(capability: Capability): Answer?

    /** Runs Android's own request for the capability's permissions; true when all were granted. */
    suspend fun requestPermissions(capability: Capability): Boolean

    /** Shows exactly what is about to happen and waits for yes or no. */
    suspend fun confirm(title: String, lines: List<Pair<String, String>>): Boolean

    /** Asks the user a question and waits for the answer; null when it was dismissed. */
    suspend fun askQuestion(question: String, options: List<String>): String?

    /** Closes the question being asked, because it was answered another way. Nothing happens when none is. */
    fun dismissQuestion() {
    }

    /**
     * Shows a change the agent wants to make to itself, a plugin or skill,
     * and waits for yes or no. A screen that can show [source] whole does;
     * the rest shows how long it is after the other lines, and the user can
     * read the file itself.
     */
    suspend fun approve(title: String, lines: List<Pair<String, String>>, source: String): Boolean =
        confirm(title, lines)

    /**
     * Shows exactly what a tool is about to do, with a way to allow the same
     * again without asking when [alwaysLabel] is given. A screen that has no
     * button for that shows it as any other confirmation.
     */
    suspend fun confirmAllowing(title: String, lines: List<Pair<String, String>>, alwaysLabel: String?): Always =
        if (confirm(title, lines)) Always.YES else Always.NO
}

/** The user, or the lack of a surface to ask on, kept the agent from a capability. The model reads the message. */
class CapabilityRefused(message: String) : IllegalArgumentException(message)

/**
 * The one gate every device tool passes before it touches anything.
 *
 * A capability with no risk is always fine. Otherwise the user is asked the
 * first time and the answer is kept: allowed for good, never, or ask every
 * time. What reaches other people or the system is never allowed for good.
 * Android's own permission dialogs follow the user's yes. It fails closed:
 * with no surface to ask on, only what was allowed for good goes through.
 */
class CapabilityGuard(
    private val consent: ConsentStore,
    /** Whether Android has granted every permission the capability needs. */
    private val systemGrants: (Capability) -> Boolean,
    /** A surface that can always be asked, such as an app-wide one; null otherwise. */
    basePrompter: AccessPrompter?,
) {
    /** The surface asked right now; null when there is none. */
    @Volatile
    var prompter: AccessPrompter? = basePrompter
        private set

    private val base: AccessPrompter? = basePrompter
    private val attached = ArrayList<Pair<Any, AccessPrompter>>()

    /**
     * A surface that can ask while it is in front, such as the chat screen or
     * the assistant bubble. The latest one attached is asked; when it detaches,
     * the one before it is asked again.
     */
    fun attach(owner: Any, prompter: AccessPrompter) = synchronized(attached) {
        attached.removeAll { it.first === owner }
        attached += owner to prompter
        this.prompter = prompter
    }

    fun detach(owner: Any) = synchronized(attached) {
        attached.removeAll { it.first === owner }
        prompter = attached.lastOrNull()?.second ?: base
    }

    /** True when the user has said never to [capability]; nothing is asked then. */
    fun denied(capability: Capability): Boolean = consent.choice(capability) == Consent.DENY

    /** Throws [CapabilityRefused] unless [capability] may be used right now. */
    suspend fun require(capability: Capability) {
        if (!admit(capability)) throw CapabilityRefused(refusal(capability))
    }

    suspend fun admit(capability: Capability): Boolean {
        if (capability.risk == Risk.NONE) return true
        if (consent.choice(capability) == Consent.DENY) return false
        val asker = prompter
            // Nobody to ask: only what was allowed for good, and only with Android agreeing.
            ?: return consent.choice(capability) == Consent.ALLOW && systemGrants(capability)
        val alwaysAllowed = consent.choice(capability) == Consent.ALLOW
        if (!alwaysAllowed || !systemGrants(capability)) {
            when (asker.ask(capability)) {
                null -> return false
                AccessPrompter.Answer.NO -> {
                    consent.set(capability, Consent.DENY)
                    return false
                }
                AccessPrompter.Answer.ALWAYS ->
                    // Reaching others is confirmed every time, however often it was allowed.
                    consent.set(capability, if (capability.risk == Risk.CRITICAL) Consent.ASK else Consent.ALLOW)
                AccessPrompter.Answer.ONCE -> Unit
            }
        }
        return androidGrant(capability, asker)
    }

    /**
     * The Android side of a capability whose use the user has just confirmed
     * in detail, such as a message they have read: the general question is
     * skipped, and only Android's own grant is seen to.
     */
    suspend fun admitConfirmed(capability: Capability): Boolean {
        if (consent.choice(capability) == Consent.DENY) return false
        val asker = prompter
            ?: return consent.choice(capability) == Consent.ALLOW && systemGrants(capability)
        return androidGrant(capability, asker)
    }

    /** The question goes to the user through the screen; nobody answering is reported, not treated as failure. */
    suspend fun askUser(question: String, options: List<String>): String? = prompter?.askQuestion(question, options)

    /** Closes the question on screen, because it was answered another way; it would otherwise stay in the way. */
    fun dismissQuestion() = prompter?.dismissQuestion()

    /** Shows exactly what a tool is about to do; false when there is nobody to show it to or the user says no. */
    suspend fun confirm(title: String, lines: List<Pair<String, String>>): Boolean = prompter?.confirm(title, lines) ?: false

    /** True when somebody can be asked right now. */
    val canAsk: Boolean get() = prompter != null

    /** An exact confirmation that may be allowed for good; null when there is nobody to show it to. */
    suspend fun confirmAllowing(title: String, lines: List<Pair<String, String>>, alwaysLabel: String?): AccessPrompter.Always? =
        prompter?.confirmAllowing(title, lines, alwaysLabel)

    /** What the user decided about [capability], kept between runs. */
    fun decision(capability: Capability): Consent = consent.choice(capability)

    /**
     * Shows a change the agent wants to make to itself, with its source;
     * false when there is nobody to show it to or the user says no.
     */
    suspend fun approve(title: String, lines: List<Pair<String, String>>, source: String): Boolean =
        prompter?.approve(title, lines, source) ?: false

    private suspend fun androidGrant(capability: Capability, asker: AccessPrompter): Boolean {
        if (systemGrants(capability)) return true
        // Only adb can grant these. Android would refuse a request here without so much as a dialog.
        if (capability.grant == Grant.ADB) return false
        return asker.requestPermissions(capability) && systemGrants(capability)
    }

    private fun refusal(capability: Capability): String {
        val what = capability.name.lowercase().replace('_', ' ')
        return when (capability.grant) {
            Grant.ADB ->
                "The agent may not use $what yet: it needs a one-time grant that only adb can give. " +
                    "request_access opens the app's Permissions & access screen, which shows the command; the grant is the user's to give."
            else ->
                "The user did not let the agent use $what. " +
                    "Do not try again on your own; ask the user if it matters."
        }
    }
}
