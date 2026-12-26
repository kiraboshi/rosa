package com.mobiinfer.demo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class BackgroundRunPolicyTest {

    @Test
    fun runOutlivesTheScreenOnlyWhenEnabledAndWorkIsActive() {
        assertTrue(BackgroundRunPolicy.shouldKeepRunAlive(backgroundRunEnabled = true, workActive = true))
        assertFalse(BackgroundRunPolicy.shouldKeepRunAlive(backgroundRunEnabled = false, workActive = true))
        assertFalse(BackgroundRunPolicy.shouldKeepRunAlive(backgroundRunEnabled = true, workActive = false))
    }

    @Test
    fun keepAliveServiceIsHeldOnlyWhileAnEnabledRunHasNoScreen() {
        assertTrue(shouldHoldService(enabled = true, workActive = true, activityVisible = false))
        // Nothing to keep alive while the user is watching the chat.
        assertFalse(shouldHoldService(enabled = true, workActive = true, activityVisible = true))
        // Nothing to keep alive once the work has ended.
        assertFalse(shouldHoldService(enabled = true, workActive = false, activityVisible = false))
        // The user opted out: the stream is cancelled in onStop as before.
        assertFalse(shouldHoldService(enabled = false, workActive = true, activityVisible = false))
    }

    @Test
    fun theAssistantsRunOutlivesTheScreenWhileItsBubbleIsUp() {
        // The bubble is there for exactly that, whatever this setting says.
        assertTrue(BackgroundRunPolicy.shouldKeepRunAlive(backgroundRunEnabled = false, workActive = true, assistantRun = true))
        // With nothing going on, or with the bubble off, the setting decides as before.
        assertFalse(BackgroundRunPolicy.shouldKeepRunAlive(backgroundRunEnabled = false, workActive = false, assistantRun = true))
        assertFalse(BackgroundRunPolicy.shouldKeepRunAlive(backgroundRunEnabled = false, workActive = true, assistantRun = false))
    }

    @Test
    fun manifestDeclaresTheAssistantBubbleAndNothingOfItReachableFromOutside() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.isFile }
            ?: error("Could not locate AndroidManifest.xml")

        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"

        fun named(tag: String, name: String): Element? {
            val found = doc.getElementsByTagName(tag)
            for (i in 0 until found.length) {
                val el = found.item(i) as Element
                if (el.getAttributeNS(androidNs, "name") == name) return el
            }
            return null
        }

        // The bubble draws over other apps, so the phone's own permission is asked for.
        assertTrue(doc.getElementsByTagName("uses-permission").let { permissions ->
            (0 until permissions.length).any { (permissions.item(it) as Element).getAttributeNS(androidNs, "name") == "android.permission.SYSTEM_ALERT_WINDOW" }
        })

        val service = named("service", ".AssistantBubbleService")
        assertTrue("Expected .AssistantBubbleService in AndroidManifest.xml", service != null)
        assertEquals("false", service!!.getAttributeNS(androidNs, "exported"))
        assertEquals("specialUse", service.getAttributeNS(androidNs, "foregroundServiceType"))
        val properties = service.getElementsByTagName("property")
        assertTrue(
            "Expected the special-use subtype to say what the service is for",
            (0 until properties.length).any {
                (properties.item(it) as Element).getAttributeNS(androidNs, "name") == "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
            },
        )

        // The bubble's own text hand-off is never read from an Intent, and nothing else may start the service or its helper.
        assertEquals("false", named("activity", ".agent.AgentPermissionActivity")!!.getAttributeNS(androidNs, "exported"))
        // Only the system may wake the bubble on a restart.
        val receiver = named("receiver", ".AssistantBootReceiver")!!
        assertEquals("true", receiver.getAttributeNS(androidNs, "exported"))
        val actions = receiver.getElementsByTagName("action")
        assertEquals(1, actions.length)
        assertEquals("android.intent.action.BOOT_COMPLETED", (actions.item(0) as Element).getAttributeNS(androidNs, "name"))
    }

    @Test
    fun manifestDeclaresBackgroundRunServiceAsUnexportedSpecialUse() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.isFile }
            ?: error("Could not locate AndroidManifest.xml")

        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"

        val services = doc.getElementsByTagName("service")
        var foundService: Element? = null
        for (i in 0 until services.length) {
            val el = services.item(i) as Element
            if (el.getAttributeNS(androidNs, "name") == ".BackgroundRunService") {
                foundService = el
                break
            }
        }
        assertTrue("Expected .BackgroundRunService in AndroidManifest.xml", foundService != null)
        assertEquals("false", foundService!!.getAttributeNS(androidNs, "exported"))
        // specialUse has no Android 15+ timeout; the wake lock needs WAKE_LOCK.
        assertEquals("specialUse", foundService.getAttributeNS(androidNs, "foregroundServiceType"))

        val properties = foundService.getElementsByTagName("property")
        var specialUseSubtype: String? = null
        for (i in 0 until properties.length) {
            val prop = properties.item(i) as Element
            if (prop.getAttributeNS(androidNs, "name") == "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE") {
                specialUseSubtype = prop.getAttributeNS(androidNs, "value")
                break
            }
        }
        assertTrue(
            "Expected non-empty PROPERTY_SPECIAL_USE_FGS_SUBTYPE on .BackgroundRunService",
            !specialUseSubtype.isNullOrBlank(),
        )
    }

    private fun shouldHoldService(enabled: Boolean, workActive: Boolean, activityVisible: Boolean): Boolean =
        BackgroundRunPolicy.shouldHoldService(
            backgroundRunEnabled = enabled,
            workActive = workActive,
            activityVisible = activityVisible,
        )
}
