package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityGuard
import com.mobiinfer.demo.agent.device.CapabilityRefused
import com.mobiinfer.demo.agent.device.Consent

/**
 * The user's say over the agent writing rules. A rule reads what the agent
 * does and can act on the phone, so every rule is shown before it is saved,
 * whether changes were allowed for good or not: what it listens for, where
 * that is sent and what it does. Only the user switching decisions off
 * altogether stops it being asked.
 */
class DecisionGate(private val guard: CapabilityGuard) {

    /** True when the agent may work with rules at all, with or without asking. */
    fun allowed(): Boolean = guard.decision(Capability.DECISIONS) != Consent.DENY

    /** Throws when the user said never to decisions. */
    fun require() {
        if (!allowed()) throw CapabilityRefused(OFF)
    }

    /**
     * The user's yes for a rule being written, shown as [source] with what
     * [lines] say of it. Throws [CapabilityRefused] when they said no, or
     * when there was nobody to ask.
     */
    suspend fun approve(title: String, lines: List<Pair<String, String>>, source: String) {
        require()
        if (!guard.canAsk) throw CapabilityRefused(NOBODY)
        if (!guard.approve(title, lines, source)) throw CapabilityRefused(DECLINED)
    }

    companion object {
        const val OFF =
            "The user switched decisions off, so the agent may not write rules. " +
                "Ask the user to allow it under Permissions & access if this needs it."
        const val NOBODY =
            "Nobody could approve this rule right now. Ask again when the chat or the assistant bubble is open."
        const val DECLINED =
            "The user did not approve this rule. Do not try again on your own; ask what they would like changed."
    }
}
