package com.mobiinfer.demo.control

/**
 * Everything the control endpoint can ask of the app or make it do, by area.
 * An interface so that the routes are tried on the JVM against a world of
 * fakes; what a build does not answer says so with 501 rather than pretending.
 */
internal fun unsupported(): Nothing = throw Fault(501, "not_supported", "This build does not answer that.")

/** What is true now. */
internal interface StateReads {
    suspend fun state(): Map<String, Any?> = unsupported()
    suspend fun engine(): Map<String, Any?> = unsupported()
    suspend fun calls(limit: Int): List<Any?> = unsupported()
    suspend fun models(): Map<String, Any?> = unsupported()
    suspend fun servers(): Map<String, Any?> = unsupported()
    suspend fun logs(source: String, limit: Int, query: String?): Map<String, Any?> = unsupported()
}

/** The model, the models, and the two API servers. */
internal interface EngineControl {
    suspend fun engineLoad(modelId: String?): Map<String, Any?> = unsupported()
    suspend fun engineUnload(): Map<String, Any?> = unsupported()
    suspend fun engineCancel(): Map<String, Any?> = unsupported()
    suspend fun engineClearContext(): Map<String, Any?> = unsupported()
    suspend fun modelSelect(modelId: String): Map<String, Any?> = unsupported()

    /**
     * Starts or stops one of the two API servers, `local` or `image`. A port
     * and the LAN switch are changed when given. The local server needs a key
     * to start unless [open] is said: the key is the one it will ask for, kept
     * in memory as when typed in Settings, and never given back.
     */
    suspend fun serverSet(
        which: String,
        on: Boolean?,
        port: Int?,
        lan: Boolean?,
        key: String?,
        open: Boolean,
    ): Map<String, Any?> = unsupported()
}

/** The conversations and what is said in them. */
internal interface ChatControl {
    suspend fun conversations(): Map<String, Any?> = unsupported()
    suspend fun conversation(id: String): Map<String, Any?> = unsupported()
    suspend fun conversationCreate(): Map<String, Any?> = unsupported()
    suspend fun conversationRename(id: String, title: String): Map<String, Any?> = unsupported()
    suspend fun conversationDelete(id: String): Map<String, Any?> = unsupported()
    suspend fun conversationOpen(id: String): Map<String, Any?> = unsupported()

    /**
     * Says [text] in [conversation] as the user typing it would. With `auto`
     * the screen takes it when it shows that conversation, and otherwise a run
     * is started without a screen; with `screen` the chat is brought to front
     * for it; with `headless` only a run without a screen is started.
     */
    suspend fun chatSend(conversation: String?, text: String, via: String): Map<String, Any?> = unsupported()

    /** Stops the turn and the run that are going. */
    suspend fun stop(): Map<String, Any?> = unsupported()
}

/** The agent's run, its tools and its own prompt. Every gate still applies to a call. */
internal interface AgentControl {
    suspend fun agentRun(): Map<String, Any?> = unsupported()
    suspend fun agentEvents(limit: Int, conversation: String?): Map<String, Any?> = unsupported()
    suspend fun agentContext(conversation: String?, trace: String?): Map<String, Any?> = unsupported()
    suspend fun agentTrace(conversation: String?, trace: String?, limit: Int): Map<String, Any?> = unsupported()
    suspend fun agentTools(): Map<String, Any?> = unsupported()
    suspend fun agentPrompt(): Map<String, Any?> = unsupported()
    suspend fun agentSetPrompt(text: String, append: Boolean): Map<String, Any?> = unsupported()
    suspend fun agentSteer(text: String): Map<String, Any?> = unsupported()
    suspend fun agentAbort(): Map<String, Any?> = unsupported()
    suspend fun agentCall(tool: String, args: Map<String, Any?>): Map<String, Any?> = unsupported()
    suspend fun agentLoadToolGroup(group: String): Map<String, Any?> = unsupported()
}

/** The rules the agent writes, what it is allowed, and the questions waiting for the user. */
internal interface RuleControl {
    suspend fun decisions(): Map<String, Any?> = unsupported()
    suspend fun decisionSetEnabled(name: String, on: Boolean): Map<String, Any?> = unsupported()
    suspend fun decisionTry(name: String, kind: String, text: String): Map<String, Any?> = unsupported()
    fun consents(): Map<String, Any?> = unsupported()
    suspend fun consentSet(capability: String, consent: String): Map<String, Any?> = unsupported()
    fun questions(): Map<String, Any?> = unsupported()

    /** Answers a question the agent asked, as its dialog's own button would have; false when it is no longer open. */
    suspend fun questionAnswer(id: String, choice: String): Map<String, Any?> = unsupported()
}

/** The settings, by name and typed. The keys are never among them. */
internal interface SettingsControl {
    fun settings(): Map<String, Any?> = unsupported()
    suspend fun settingsPatch(changes: Map<String, Any?>): Map<String, Any?> = unsupported()
}

/** The screen in front, read and driven. */
internal interface ScreenControl {
    suspend fun screen(): Map<String, Any?> = unsupported()

    /** The view trees of the app's windows: a map for `json`, the lines of `UiTree.dump` for `text`. */
    suspend fun screenTree(format: String): Any? = unsupported()
    suspend fun screenScreenshot(maxEdge: Int): Reply = unsupported()
    suspend fun screenOpen(screen: String, conversation: String?): Map<String, Any?> = unsupported()
    suspend fun screenClick(id: String?, text: String?, node: Int?, long: Boolean): Map<String, Any?> = unsupported()
    suspend fun screenType(id: String?, node: Int?, text: String, replace: Boolean): Map<String, Any?> = unsupported()
    suspend fun screenScroll(direction: String, node: Int?): Map<String, Any?> = unsupported()
    suspend fun screenGesture(x1: Int, y1: Int, x2: Int, y2: Int, milliseconds: Int): Map<String, Any?> = unsupported()
    suspend fun screenBack(): Map<String, Any?> = unsupported()

    /** Switches the assistant's bubble on or off, as its switch in Settings does. */
    suspend fun screenBubble(on: Boolean): Map<String, Any?> = unsupported()
}

/** The endpoint's own account of itself. */
internal interface ControlSelf {
    fun control(): Map<String, Any?> = unsupported()
    fun controlAudit(limit: Int): Map<String, Any?> = unsupported()
    suspend fun controlRotate(): Map<String, Any?> = unsupported()
    suspend fun controlOff(): Map<String, Any?> = unsupported()
}

internal interface ControlWorld :
    StateReads, EngineControl, ChatControl, AgentControl, RuleControl, SettingsControl, ScreenControl, ControlSelf
