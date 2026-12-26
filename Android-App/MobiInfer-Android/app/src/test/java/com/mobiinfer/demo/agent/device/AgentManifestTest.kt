package com.mobiinfer.demo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The manifest side of the agent's reach: what the code asks for has to be declared, and declared safely. */
class AgentManifestTest {

    private val androidNs = "http://schemas.android.com/apk/res/android"

    private fun parse(path: String): Document {
        val candidates = listOf(File("src/main/$path"), File("app/src/main/$path"))
        val file = candidates.firstOrNull { it.isFile } ?: error("Could not locate $path from ${File(".").absolutePath}")
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)
    }

    private val manifest: Document by lazy { parse("AndroidManifest.xml") }

    private fun elements(tag: String): List<Element> = (0 until manifest.getElementsByTagName(tag).length)
        .map { manifest.getElementsByTagName(tag).item(it) as Element }

    private fun named(tag: String, name: String): Element = elements(tag).firstOrNull { it.getAttributeNS(androidNs, "name") == name }
        ?: error("No $tag named $name in the manifest")

    @Test
    fun everyPermissionACapabilityNeedsIsDeclared() {
        val declared = elements("uses-permission").map { it.getAttributeNS(androidNs, "name") }.toSet()
        for (capability in Capability.entries) {
            for (permission in capability.permissions) {
                assertTrue("${capability.name} needs $permission, and the manifest does not declare it", permission in declared)
            }
        }
        // The two that only adb can grant are development permissions, kept as such.
        for (grant in listOf("android.permission.WRITE_SECURE_SETTINGS", "android.permission.READ_LOGS")) {
            val uses = elements("uses-permission").first { it.getAttributeNS(androidNs, "name") == grant }
            assertEquals("", uses.getAttributeNS(androidNs, "maxSdkVersion"))
        }
    }

    @Test
    fun theControlServiceIsThereForTheUserToSwitchOnAndAsksForWhatTheToolsDo() {
        val service = named("service", ".agent.device.AgentAccessibilityService")
        // Only the system may bind it, whoever may see it in the list of services.
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", service.getAttributeNS(androidNs, "permission"))
        val metadata = service.getElementsByTagName("meta-data").item(0) as Element
        assertEquals("@xml/agent_accessibility_service", metadata.getAttributeNS(androidNs, "resource"))
        val config = parse("res/xml/agent_accessibility_service.xml").documentElement
        for (needed in listOf("canRetrieveWindowContent", "canPerformGestures", "canTakeScreenshot")) {
            assertEquals(needed, "true", config.getAttributeNS(androidNs, needed))
        }
        // What it is for is said in the user's own language, where they switch it on.
        assertEquals("@string/agent_accessibility_description", config.getAttributeNS(androidNs, "description"))
        // No app is left out, and nothing is done on its own: the tools act, the service only lets them.
        assertEquals("", config.getAttributeNS(androidNs, "packageNames"))
    }

    @Test
    fun theNotificationListenerIsThereForTheUserToSwitchOnAndOnlyTheSystemMayBindIt() {
        val service = named("service", ".agent.device.AgentNotificationService")
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", service.getAttributeNS(androidNs, "permission"))
        val actions = service.getElementsByTagName("action")
        assertEquals(1, actions.length)
        assertEquals("android.service.notification.NotificationListenerService", (actions.item(0) as Element).getAttributeNS(androidNs, "name"))
        // Reading messages and calls is asked of Android itself, in its own dialog: never limited to an older system.
        for (permission in listOf("android.permission.READ_SMS", "android.permission.READ_CALL_LOG")) {
            val uses = elements("uses-permission").first { it.getAttributeNS(androidNs, "name") == permission }
            assertEquals("", uses.getAttributeNS(androidNs, "maxSdkVersion"))
        }
    }

    @Test
    fun shizukuHandsItsBinderToTheProviderAndNobodyElse() {
        val provider = named("provider", "rikka.shizuku.ShizukuProvider")
        assertEquals("\${applicationId}.shizuku", provider.getAttributeNS(androidNs, "authorities"))
        assertEquals("true", provider.getAttributeNS(androidNs, "exported"))
        assertEquals("android.permission.INTERACT_ACROSS_USERS_FULL", provider.getAttributeNS(androidNs, "permission"))
        assertEquals("false", provider.getAttributeNS(androidNs, "multiprocess"))
        val queried = elements("queries").single().getElementsByTagName("package")
        assertTrue((0 until queried.length).any { (queried.item(it) as Element).getAttributeNS(androidNs, "name") == "moe.shizuku.privileged.api" })
    }

    @Test
    fun theStopsOfTheAgentAreNotForOtherAppsToSend() {
        assertEquals("false", named("receiver", ".agent.device.AgentStopReceiver").getAttributeNS(androidNs, "exported"))
    }
}
