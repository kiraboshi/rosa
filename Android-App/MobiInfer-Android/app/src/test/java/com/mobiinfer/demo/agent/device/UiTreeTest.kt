package com.mobiinfer.demo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class UiTreeTest {

    @Test
    fun aScreenIsAFewLinesInReadingOrder() {
        val screen = holder(
            holder(node(text = "OK", bounds = intArrayOf(540, 1820, 960, 1960)), clickable = true, bounds = intArrayOf(500, 1800, 1000, 2000)),
            node(desc = "Search", id = "com.example:id/search", editable = true, bounds = intArrayOf(0, 100, 1080, 200)),
            node(clickable = true, bounds = intArrayOf(20, 20, 120, 120)),
            node(text = "Off screen", visible = false),
            bounds = intArrayOf(0, 0, 1080, 2340),
        )
        // The button the label sits in is left out; the icon button that says nothing is kept, as it can still be tapped.
        assertEquals(
            UiTree.LEGEND + "\n" +
                "- text=\"OK\" (540,1820)-(960,1960)\n" +
                "- desc=\"Search\" id=\"com.example:id/search\" [editable] (0,100)-(1080,200)\n" +
                "- [clickable] (20,20)-(120,120)",
            UiTree.dump(screen),
        )
    }

    @Test
    fun aButtonWithItsOwnLabelIsAListOfOneAndQuotesAreEscaped() {
        assertEquals(UiTree.LEGEND + "\n- text=\"Cancel\" [clickable] (0,0)-(100,100)", UiTree.dump(node(text = "Cancel", clickable = true)))
        assertEquals(UiTree.LEGEND + "\n- text=\"Say \\\"hi\\\"\\nthere\" (0,0)-(100,100)", UiTree.dump(node(text = "Say \"hi\"\nthere")))
        assertEquals(UiTree.LEGEND + "\n- text=\"a\\\\b\" (0,0)-(100,100)", UiTree.dump(node(text = "a\\b")))
        assertEquals(UiTree.LEGEND + "\n- text=\"" + "x".repeat(120) + "…\" (0,0)-(100,100)", UiTree.dump(node(text = "x".repeat(400))))
    }

    @Test
    fun nothingToReadSaysSo() {
        assertEquals("Nothing is on screen that can be read.", UiTree.dump(null))
        assertEquals("Nothing on screen says what it is; use a screenshot to look at it.", UiTree.dump(holder()))
        assertEquals("Nothing on screen says what it is; use a screenshot to look at it.", UiTree.dump(node()))
        assertEquals("Nothing on screen says what it is; use a screenshot to look at it.", UiTree.dump(node(visible = false)))
    }

    @Test
    fun aLongScreenIsCutWithANote() {
        val many = (1..130).map { node(text = "Item $it") }.toTypedArray()
        val lines = UiTree.dump(holder(*many)).lines()
        assertEquals(122, lines.size)
        assertEquals("- text=\"Item 1\" (0,0)-(100,100)", lines[1])
        assertEquals("- text=\"Item 120\" (0,0)-(100,100)", lines[120])
        assertEquals("[... and 10 more nodes.]", lines[121])
    }

    private val first = node(text = "Settings", bounds = intArrayOf(0, 0, 10, 10))
    private val second = node(text = "Settings", clickable = true, bounds = intArrayOf(20, 20, 30, 30))
    private val titled = node(text = "Settings app", desc = "Opens settings")
    private val withId = node(id = "com.example:id/ok")
    private val hidden = node(text = "Settings", visible = false)
    private val screen = holder(first, second, titled, withId, hidden, node(text = "Other"))

    @Test
    fun somethingIsFoundByWhatItShowsExactFirstAndTappableFirst() {
        assertEquals(listOf(second, first), UiTree.find(screen, "Settings", null))
        assertEquals(listOf(second, first, titled), UiTree.find(screen, "settings", null))
        assertEquals(listOf(titled), UiTree.find(screen, "Opens settings", null))
        assertEquals(listOf(second, first, titled), UiTree.find(screen, "tting", null))
        assertEquals(emptyList<UiNode>(), UiTree.find(screen, "Nope", null))
    }

    @Test
    fun somethingIsFoundByItsIdWholeOrShort() {
        assertEquals(listOf(withId), UiTree.find(screen, null, "ok"))
        assertEquals(listOf(withId), UiTree.find(screen, null, "com.example:id/ok"))
        assertEquals(listOf(withId), UiTree.find(screen, null, "ID/OK"))
        assertEquals(emptyList<UiNode>(), UiTree.find(screen, null, "cancel"))
    }

    @Test
    fun nothingAskedForFindsNothing() {
        assertEquals(emptyList<UiNode>(), UiTree.find(screen, null, null))
        assertEquals(emptyList<UiNode>(), UiTree.find(screen, "  ", " "))
        assertEquals(emptyList<UiNode>(), UiTree.find(null, "Settings", null))
    }

    @Test
    fun aLabelIsTappedThroughTheButtonItIsIn() {
        val label = node(text = "OK")
        val button = holder(label, clickable = true)
        assertSame(button, UiTree.clickTarget(label))
        assertSame(button, UiTree.clickTarget(button))
        val alone = node(text = "OK")
        assertSame(alone, UiTree.clickTarget(alone))
    }

    @Test
    fun aNodeIsCalledByWhatItShows() {
        assertEquals("\"OK\"", UiTree.nameOf(node(text = "OK")))
        assertEquals("\"Confirms\"", UiTree.nameOf(node(text = "  ", desc = "Confirms")))
        assertEquals("the control with id \"com.example:id/ok\"", UiTree.nameOf(node(id = "com.example:id/ok")))
        assertEquals("the place at (50, 50)", UiTree.nameOf(node()))
        assertEquals("\"" + "x".repeat(80) + "\"", UiTree.nameOf(node(text = "x".repeat(100))))
    }
}
