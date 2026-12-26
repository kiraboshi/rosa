package com.mobiinfer.demo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Test

class AccessStateTest {

    @Test
    fun theGrantOnlyAdbCanGiveIsWrittenOutReadyToType() {
        assertEquals(
            "adb shell pm grant com.mobiinfer.demo.fork android.permission.WRITE_SECURE_SETTINGS",
            AccessState.grantCommand("com.mobiinfer.demo.fork", "android.permission.WRITE_SECURE_SETTINGS"),
        )
    }

    @Test
    fun whatIsConfirmedEveryTimeCannotBeAllowedForGood() {
        assertEquals(listOf(Consent.ASK, Consent.DENY), AccessState.choices(Capability.SHELL))
        assertEquals(listOf(Consent.ASK, Consent.DENY), AccessState.choices(Capability.MESSAGES))
        // Everything else can be.
        assertEquals(Consent.entries, AccessState.choices(Capability.SETTINGS))
        assertEquals(Consent.entries, AccessState.choices(Capability.ACCESSIBILITY))
        assertEquals(Consent.entries, AccessState.choices(Capability.PLUGINS))
    }
}
