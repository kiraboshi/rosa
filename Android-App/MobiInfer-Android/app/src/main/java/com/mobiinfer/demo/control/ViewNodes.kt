package com.mobiinfer.demo.control

import android.content.res.Resources
import android.graphics.Rect
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup
import android.widget.Checkable
import android.widget.EditText
import android.widget.TextView

/**
 * One view of the app's own window: what it is called, what it shows, what
 * can be done with it and where it is. An interface, so that finding a view
 * by its id or its text is tried on the JVM against views of a fake.
 */
internal interface ViewLike {
    /** The last part of the resource id, such as `btn_send`; null when the view has none. */
    val shortId: String?
    val fullId: String?

    /** What it shows; a password field shows nothing here. */
    val text: String?
    val description: String?

    /** What kind of view it is, by the name of its class. */
    val kind: String
    val clickable: Boolean
    val editable: Boolean
    val enabled: Boolean
    val checked: Boolean?
    val focused: Boolean

    /** Left, top, right and bottom on the screen, in pixels; all zero when it shows nothing. */
    val bounds: IntArray
    val parent: ViewLike?
    val children: List<ViewLike>

    val shown: Boolean
        get() = bounds[2] > bounds[0] && bounds[3] > bounds[1]
}

internal object Targeting {

    const val LIMIT = 600

    /** Every view that shows something, in reading order and at most [limit] of them. */
    fun shown(roots: List<ViewLike>, limit: Int = LIMIT): List<ViewLike> {
        val out = ArrayList<ViewLike>()
        fun walk(node: ViewLike) {
            if (out.size >= limit || !node.shown) return
            out += node
            for (child in node.children) walk(child)
        }
        roots.forEach { walk(it) }
        return out
    }

    /**
     * The view a caller meant. By its id first, whole or short, exactly and
     * then as a part; then by what it shows, its text or its description,
     * exactly and then as a part. Among those that match alike, the one that
     * can be clicked comes first.
     */
    fun find(roots: List<ViewLike>, id: String?, text: String?): ViewLike? {
        val shown = shown(roots)
        if (!id.isNullOrBlank()) {
            exactId(shown, id)?.let { return it }
            shown.filter { it.shortId?.contains(id, ignoreCase = true) == true || it.fullId?.contains(id) == true }
                .sortedByDescending { it.clickable }
                .firstOrNull()
                ?.let { return it }
        }
        if (!text.isNullOrBlank()) {
            shown.filter { it.text == text || it.description == text }
                .sortedByDescending { it.clickable }
                .firstOrNull()
                ?.let { return it }
            shown.filter { it.text?.contains(text, ignoreCase = true) == true || it.description?.contains(text, ignoreCase = true) == true }
                .sortedByDescending { it.clickable }
                .firstOrNull()
                ?.let { return it }
        }
        return null
    }

    private fun exactId(shown: List<ViewLike>, id: String): ViewLike? =
        shown.filter { it.shortId == id || it.fullId == id }.sortedByDescending { it.clickable }.firstOrNull()

    /** The view itself when it can be clicked, else the nearest one around it that can. */
    fun clickTarget(node: ViewLike): ViewLike? {
        var at: ViewLike? = node
        while (at != null) {
            if (at.clickable && at.enabled) return at
            at = at.parent
        }
        return null
    }

    /** The view itself when it takes text, else the nearest one around it that does. */
    fun editTarget(node: ViewLike): ViewLike? {
        var at: ViewLike? = node
        while (at != null) {
            if (at.editable && at.enabled) return at
            at = at.parent
        }
        return null
    }

    fun editors(roots: List<ViewLike>): List<ViewLike> = shown(roots).filter { it.editable && it.enabled }

    fun focusedEditor(roots: List<ViewLike>): ViewLike? = editors(roots).firstOrNull { it.focused }
}

/** The numbers of one tree: a caller names a view by the number it had there. */
internal class Numbering {
    private val byNumber = HashMap<Int, ViewLike>()
    private val byView = HashMap<ViewLike, Int>()

    val size: Int
        get() = byNumber.size

    fun assign(nodes: List<ViewLike>) {
        nodes.forEachIndexed { index, node ->
            byNumber[index + 1] = node
            byView[node] = index + 1
        }
    }

    fun number(node: ViewLike): Int? = byView[node]

    fun node(number: Int): ViewLike? = byNumber[number]
}

/** How the trees of the app's windows are written for a caller. */
internal object TreeJson {

    class Window(val index: Int, val kind: String, val root: ViewLike?, val width: Int, val height: Int)

    const val MAX_NODES = 400

    /**
     * The tree for a caller: each window with the views in it that show
     * something, in reading order, numbered from 1 across the windows. A
     * window with more than [MAX_NODES] such views is cut, and that is said.
     */
    fun render(windows: List<Window>): Map<String, Any?> {
        val numbering = Numbering()
        val counted = windows.map { window ->
            window.root?.let { root -> Targeting.shown(listOf(root), MAX_NODES) } ?: emptyList()
        }
        numbering.assign(counted.flatten())
        var truncated = false
        val written = windows.mapIndexed { index, window ->
            val nodes = counted[index]
            if (nodes.size >= MAX_NODES) truncated = true
            mapOf(
                "index" to window.index,
                "kind" to window.kind,
                "width" to window.width,
                "height" to window.height,
                "nodes" to nodes.map { node(it, numbering) },
            )
        }
        return mapOf("windows" to written, "count" to numbering.size, "truncated" to truncated)
    }

    fun node(node: ViewLike, numbering: Numbering): Map<String, Any?> = mapOf(
        "n" to numbering.number(node),
        "id" to node.shortId,
        "class" to node.kind,
        "text" to node.text,
        "desc" to node.description,
        "clickable" to node.clickable,
        "editable" to node.editable,
        "enabled" to node.enabled,
        "checked" to node.checked,
        "focused" to node.focused,
        "bounds" to node.bounds.toList(),
        "parent" to node.parent?.let { numbering.number(it) },
    )
}

/** A [ViewLike] over a real view of the app's own window; also a [com.mobiinfer.demo.agent.device.UiNode], so `UiTree.dump` writes it as it writes the accessibility tree. */
internal class ViewNode(val view: View, override val parent: ViewNode?) : ViewLike, com.mobiinfer.demo.agent.device.UiNode {
    private val under = ArrayList<ViewNode>()

    override val children: List<ViewNode>
        get() = under

    override val viewId: String?
        get() = fullId

    override val visible: Boolean
        get() = shown

    override val shortId: String? = ViewNodes.shortIdOf(view)
    override val fullId: String? = ViewNodes.fullIdOf(view)
    override val text: String? = ViewNodes.textOf(view)
    override val description: String? = view.contentDescription?.toString()?.take(ViewNodes.MAX_TEXT)
    override val kind: String = view.javaClass.simpleName
    override val clickable: Boolean = view.isClickable
    override val editable: Boolean = view is EditText
    override val enabled: Boolean = view.isEnabled
    override val checked: Boolean? = (view as? Checkable)?.isChecked
    override val focused: Boolean = view.isFocused
    override val bounds: IntArray = IntArray(4).also { place ->
        val rect = Rect()
        if (view.isShown && view.getGlobalVisibleRect(rect)) {
            place[0] = rect.left
            place[1] = rect.top
            place[2] = rect.right
            place[3] = rect.bottom
        }
    }

    internal fun add(child: ViewNode) {
        under += child
    }
}

/** Reads the app's own views into [ViewNode]s. All of it on the main thread. */
internal object ViewNodes {

    const val MAX_NODES = 800
    const val MAX_TEXT = 500
    private const val MAX_DEPTH = 60

    /** True when the last [scan] left views out. */
    @Volatile
    var truncated: Boolean = false
        private set

    /** The tree under [root], with what is not shown left out; at most [MAX_NODES] views. */
    fun scan(root: View): ViewNode? {
        truncated = false
        return build(root, null, 0, IntArray(1))
    }

    /** One view on its own, without what is under it. */
    fun single(view: View): ViewNode = ViewNode(view, null)

    private fun build(view: View, parent: ViewNode?, depth: Int, budget: IntArray): ViewNode? {
        if (budget[0] >= MAX_NODES || depth > MAX_DEPTH) {
            truncated = true
            return null
        }
        budget[0]++
        val node = ViewNode(view, parent)
        // What shows nothing has nothing under it that shows either.
        if (view is ViewGroup && node.shown) {
            for (index in 0 until view.childCount) {
                val child = view.getChildAt(index) ?: continue
                build(child, node, depth + 1, budget)?.let(node::add)
            }
        }
        return node
    }

    fun shortIdOf(view: View): String? {
        if (view.id == View.NO_ID) return null
        return runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
    }

    fun fullIdOf(view: View): String? {
        if (view.id == View.NO_ID) return null
        return runCatching { view.resources.getResourceName(view.id) }.getOrNull()
    }

    /** A text view's text; nothing for a field that hides what is typed into it. */
    fun textOf(view: View): String? {
        val text = (view as? TextView)?.text?.toString() ?: return null
        if (view is EditText && hidesText(view)) return null
        return text.take(MAX_TEXT)
    }

    private fun hidesText(field: EditText): Boolean {
        val variation = field.inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION)
        if (variation == InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD) return true
        if (variation == InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) return true
        if (variation == InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD) return true
        return field.transformationMethod is PasswordTransformationMethod
    }
}
