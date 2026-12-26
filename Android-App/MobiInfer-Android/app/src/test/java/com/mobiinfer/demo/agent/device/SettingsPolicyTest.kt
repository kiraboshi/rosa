package com.mobiinfer.demo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SettingsPolicyTest {

    @Test
    fun theNamespacesAreAndroidsOwn() {
        assertEquals(listOf("system", "secure", "global"), SettingsPolicy.NAMESPACES)
        assertEquals("secure", SettingsPolicy.namespace(" Secure "))
        val error = assertThrows(IllegalArgumentException::class.java) { SettingsPolicy.namespace("lock_screen") }
        assertEquals("The namespace is one of: system, secure, global; \"lock_screen\" is not", error.message)
    }

    @Test
    fun whatCouldHoldASecretIsNotRead() {
        assertEquals("screen_brightness", SettingsPolicy.forKeyRead(" screen_brightness\n"))
        assertEquals("wifi_on", SettingsPolicy.forKeyRead("wifi_on"))
        for (key in listOf("lockscreen.password", "my_token", "BiometricStuff", "frp_persist_data", "user_credential", "lock_pattern")) {
            val error = assertThrows(key, IllegalArgumentException::class.java) { SettingsPolicy.forKeyRead(key) }
            assertEquals("\"$key\" can hold a secret; the agent does not read it", error.message)
        }
    }

    @Test
    fun whatKeepsThePhoneOrTheAgentsOwnAccessSafeIsNeverWritten() {
        // Reading them is fine: the agent may report whether adb is on.
        assertEquals("adb_enabled", SettingsPolicy.forKeyRead("adb_enabled"))
        for (key in listOf(
            "adb_enabled", "adb_wifi_enabled", "development_settings_enabled", "install_non_market_apps",
            "package_verifier_enable", "accessibility_enabled", "enabled_accessibility_services",
            "touch_exploration_enabled", "device_provisioned",
        )) {
            val error = assertThrows(key, IllegalArgumentException::class.java) { SettingsPolicy.forKeyWrite(key) }
            assertEquals("\"$key\" keeps the phone or the agent's own access safe; it is not changed", error.message)
        }
        assertEquals("screen_brightness", SettingsPolicy.forKeyWrite("screen_brightness"))
    }

    @Test
    fun keysAreWhatAndroidCallsThem() {
        assertEquals("bluetooth_address", SettingsPolicy.forKeyRead(" bluetooth_address "))
        // A colon is Android's own way of telling one user's or slot's setting from another's.
        assertEquals("wifi_scan_always_enabled:5", SettingsPolicy.forKeyRead("wifi_scan_always_enabled:5"))
        assertEquals(200, SettingsPolicy.forKeyRead("x".repeat(200)).length)
        for (key in listOf("", "   ", "a b", "key;rm", "x".repeat(201))) {
            val error = assertThrows(key, IllegalArgumentException::class.java) { SettingsPolicy.forKeyRead(key) }
            assertEquals("Give the setting's key, such as \"screen_brightness\"", error.message)
        }
    }

    @Test
    fun valuesAreShortAndBlankClears() {
        assertNull(SettingsPolicy.value(null))
        assertNull(SettingsPolicy.value("   "))
        assertEquals("on", SettingsPolicy.value(" on "))
        assertEquals(500, SettingsPolicy.value("x".repeat(500))!!.length)
        val error = assertThrows(IllegalArgumentException::class.java) { SettingsPolicy.value("x".repeat(501)) }
        assertEquals("The value is at most 500 characters", error.message)
    }
}
