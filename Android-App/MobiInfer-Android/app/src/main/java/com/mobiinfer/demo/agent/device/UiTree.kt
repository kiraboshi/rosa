package com.mobiinfer.demo.agent.device

/**
 * One node of what is on screen, as the accessibility service sees it. An
 * interface so the reading of a screen can be tried on the JVM.
 */
interface UiNode {
    /** The full resource id, such as `com.example:id/ok`; null when it has none. */
    val viewId: String?

    val text: String?

    /** What the node says it is for someone who cannot see it. */
    val description: String?

    val clickable: Boolean

    val editable: Boolean

    val visible: Boolean

    /** Left, top, right and bottom, in screen pixels. */
    val bounds: IntArray

    /** The node this one is in; null for the root. */
    val parent: UiNode? get() = null

    val children: List<UiNode>

    val centerX: Int get() = (bounds[0] + bounds[2]) / 2

    val centerY: Int get() = (bounds[1] + bounds[3]) / 2
}

/** Turns a window into a few lines the model can read and act on. */
object UiTree {

    const val MAX_NODES = 120
    private const val MAX_TEXT = 120
    private const val MAX_DEPTH = 40

    /** What the lines of [dump] mean, said once above them. */
    const val LEGEND =
        "(What is on screen. text, desc and id are what a control shows or is called; [clickable] and [editable] say what " +
            "can be done with it; (x1,y1)-(x2,y2) is where it is, in pixels.)"

    /**
     * What is on screen, one line a node that says something or does
     * something, in reading order, with where it is. A line:
     *
     *     - text="OK" desc="Confirms" id="com.example:id/ok" [clickable] [editable] (540,1820)-(960,1960)
     *
     * A button whose label is a node of its own is tapped through the label,
     * so the button itself is left out; one that says nothing and has nothing
     * under it that does is kept, since it can still be tapped where it is.
     */
    fun dump(root: UiNode?): String {
        if (root == null) return "Nothing is on screen that can be read."
        val lines = ArrayList<String>()
        var left = 0

        /** True when the node or something under it earned a line. */
        fun visit(node: UiNode, depth: Int): Boolean {
            if (depth > MAX_DEPTH || !node.visible) return false
            val own = node.text?.isNotBlank() == true || node.description?.isNotBlank() == true || node.viewId?.isNotBlank() == true
            val start = lines.size
            var below = false
            for (child in node.children) if (visit(child, depth + 1)) below = true
            val worth = own || node.editable || (node.clickable && !below)
            if (worth) {
                if (lines.size < MAX_NODES) lines.add(start, line(node)) else left++
            }
            return worth
        }

        visit(root, 0)
        if (lines.isEmpty()) return "Nothing on screen says what it is; use a screenshot to look at it."
        return LEGEND + "\n" + lines.joinToString("\n") + if (left > 0) "\n[... and $left more nodes.]" else ""
    }

    private fun line(node: UiNode): String = buildString {
        append("- ")
        node.text?.takeIf { it.isNotBlank() }?.let { append("text=").append(quote(it)).append(' ') }
        node.description?.takeIf { it.isNotBlank() }?.let { append("desc=").append(quote(it)).append(' ') }
        node.viewId?.takeIf { it.isNotBlank() }?.let { append("id=\"").append(it).append("\" ") }
        if (node.clickable) append("[clickable] ")
        if (node.editable) append("[editable] ")
        append("(").append(node.bounds[0]).append(',').append(node.bounds[1]).append(")-(")
            .append(node.bounds[2]).append(',').append(node.bounds[3]).append(')')
    }

    private fun quote(text: String): String {
        val shown = if (text.length > MAX_TEXT) text.take(MAX_TEXT) + "…" else text
        return "\"" + shown.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
    }

    /**
     * The nodes whose text, description or id is [text] or [id]: an exact
     * match first, then one that contains it. Of those, the ones that can be
     * tapped come first. Empty when there is none.
     */
    fun find(root: UiNode?, text: String?, id: String?): List<UiNode> {
        if (root == null) return emptyList()
        val wantedText = text?.trim()?.takeIf { it.isNotEmpty() }
        val wantedId = id?.trim()?.takeIf { it.isNotEmpty() }
        if (wantedText == null && wantedId == null) return emptyList()
        val all = ArrayList<UiNode>()

        fun walk(node: UiNode) {
            if (!node.visible) return
            all += node
            node.children.forEach(::walk)
        }

        walk(root)
        fun ids(node: UiNode): List<String> = listOfNotNull(node.viewId, node.viewId?.substringAfterLast('/'))
        fun same(node: UiNode): Boolean =
            (wantedText != null && (node.text == wantedText || node.description == wantedText)) ||
                (wantedId != null && ids(node).any { it == wantedId })
        fun part(node: UiNode): Boolean =
            (wantedText != null && (node.text?.contains(wantedText, ignoreCase = true) == true || node.description?.contains(wantedText, ignoreCase = true) == true)) ||
                (wantedId != null && ids(node).any { it.endsWith(wantedId, ignoreCase = true) })
        return all.filter(::same).ifEmpty { all.filter(::part) }.sortedByDescending { clickTarget(it).clickable }
    }

    /** The node to tap for [node]: the first of it and what it is in that takes a tap. */
    fun clickTarget(node: UiNode): UiNode {
        var current = node
        // A tree has no loop; the bound is only for a tree that was not made by the service.
        var up = 0
        while (!current.clickable && up++ < MAX_DEPTH) current = current.parent ?: break
        return current
    }

    /** What a node is called in a message to the model: its text, its description, its id, or its place. */
    fun nameOf(node: UiNode): String =
        node.text?.takeIf { it.isNotBlank() }?.let { "\"${it.take(MAX_NAME)}\"" }
            ?: node.description?.takeIf { it.isNotBlank() }?.let { "\"${it.take(MAX_NAME)}\"" }
            ?: node.viewId?.takeIf { it.isNotBlank() }?.let { "the control with id \"$it\"" }
            ?: "the place at (${node.centerX}, ${node.centerY})"

    private const val MAX_NAME = 80
}
