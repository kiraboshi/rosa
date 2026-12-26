package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityGuard
import com.mobiinfer.demo.agent.device.CapabilityRefused
import com.mobiinfer.demo.agent.device.Consent

/**
 * The user's say over the agent changing itself: writing plugins, skills and
 * its standing instructions. What they decided about the plugins capability
 * is the policy. Asked each time, which is the default, means the user sees
 * every change and its source before it is made.
 */
class ExtensionGate(private val guard: CapabilityGuard) {

    /** True when the agent may change itself at all, with or without asking. */
    fun allowed(): Boolean = guard.decision(Capability.PLUGINS) != Consent.DENY

    /** Throws when the user switched self-extension off. */
    fun require() {
        if (!allowed()) throw CapabilityRefused(OFF)
    }

    /**
     * The user's yes for a change: nothing is asked when they allowed that,
     * and [lines] with the change's [source] are shown otherwise. Throws
     * [CapabilityRefused] when they said no, or when there was nobody to ask.
     *
     * With [alwaysAsk] the user is asked even after allowing changes for good:
     * for what the agent may not change unseen, its own prompt.
     */
    suspend fun approve(title: String, lines: List<Pair<String, String>>, source: String, alwaysAsk: Boolean = false) {
        require()
        if (!alwaysAsk && guard.decision(Capability.PLUGINS) == Consent.ALLOW) return
        if (!guard.canAsk) throw CapabilityRefused(NOBODY)
        if (!guard.approve(title, lines, source)) throw CapabilityRefused(DECLINED)
    }

    companion object {
        const val OFF =
            "The user switched off plugins and skills, so the agent may not change itself. " +
                "Ask the user to allow it under Permissions & access if this needs it."
        const val NOBODY =
            "Nobody could approve this change right now. Ask again when the chat or the assistant bubble is open."
        const val DECLINED =
            "The user did not approve this change. Do not try again on your own; ask what they would like changed."
    }
}
