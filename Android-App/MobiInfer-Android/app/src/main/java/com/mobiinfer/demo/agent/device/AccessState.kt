package com.mobiinfer.demo.agent.device

/** What the Permissions & access screen works out, apart from anything Android draws. */
object AccessState {

    /** The line to type on a computer for a grant that only adb can give. */
    fun grantCommand(packageName: String, permission: String): String = "adb shell pm grant $packageName $permission"

    /**
     * The answers that can be kept for a capability. What reaches other
     * people or runs as a command is confirmed on every use, so it cannot be
     * allowed for good.
     */
    fun choices(capability: Capability): List<Consent> =
        if (capability.risk == Risk.CRITICAL) listOf(Consent.ASK, Consent.DENY) else Consent.entries
}
