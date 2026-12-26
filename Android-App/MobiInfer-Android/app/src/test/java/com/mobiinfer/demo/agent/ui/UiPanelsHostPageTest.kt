package com.mobiinfer.demo.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The one page a panel's WebView is given, and where it comes from. */
class UiPanelsHostPageTest {

    private val page = "${UiPanels.PATH}${UiPanels.HOST_PAGE}"

    @Test
    fun theHostPageIsAskedForWhereItIsKept() {
        assertEquals("https://${UiPanels.DOMAIN}$page", UiPanels.hostPageUrl())
        // What the WebView asks for, and the asset it is then read from.
        assertEquals("agent-ui/host.html", UiPanels.hostAssetPath("https", UiPanels.DOMAIN, page))
        // … which is where the app packs it.
        val kept = listOf(File("src/main/assets"), File("app/src/main/assets")).any { File(it, "agent-ui/${UiPanels.HOST_PAGE}").isFile }
        assertTrue("host.html not found from ${File(".").absolutePath}", kept)
    }

    @Test
    fun nothingElseIsHandedOut() {
        for (ask in listOf(
            Triple("http", UiPanels.DOMAIN, page),
            Triple("https", "example.com", page),
            Triple("https", UiPanels.DOMAIN + ".example.com", page),
            Triple("https", UiPanels.DOMAIN, UiPanels.PATH),
            Triple("https", UiPanels.DOMAIN, "${UiPanels.PATH}other.html"),
            Triple("https", UiPanels.DOMAIN, "/$page"),
            Triple("https", UiPanels.DOMAIN, "$page/"),
            Triple("https", UiPanels.DOMAIN, "${UiPanels.PATH}../$page"),
            Triple("https", null, page),
            Triple("https", UiPanels.DOMAIN, null),
        )) {
            assertNull(ask.toString(), UiPanels.hostAssetPath(ask.first, ask.second, ask.third))
        }
    }
}
