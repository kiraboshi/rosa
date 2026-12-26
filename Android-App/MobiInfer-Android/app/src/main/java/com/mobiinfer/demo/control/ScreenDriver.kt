package com.mobiinfer.demo.control

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.recyclerview.widget.RecyclerView
import com.mobiinfer.demo.AssistantBubbleService
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.agent.device.UiTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * Reads and drives the screen of the app that is in front: its own window
 * and its dialogs, found by id, by text or by the number of a tree. Nothing
 * here reaches another app's window. Everything runs on the main thread, and
 * everything answers `screen_not_in_front` when the app is in the background.
 */
internal object ScreenDriver {

    /** The views of the last tree, by the numbers a caller knows them by. */
    @Volatile
    private var handles: Map<Int, View> = emptyMap()

    private suspend fun <T> main(block: suspend () -> T): T = withContext(Dispatchers.Main) { block() }

    private fun front(): Activity =
        ActivityTracker.resumed ?: throw Fault(409, "screen_not_in_front", "No screen of the app is in front. Ask for one with POST /v1/screen/open.")

    /** The windows to read and to act on: the Activity's own first, then its dialogs, the newest last. The agent's questions are left out: they are answered, not tapped. */
    private fun windows(activity: Activity): List<View> {
        val own = activity.window.decorView
        val questions = PendingQuestions.windows()
        return listOf(own) + WindowTracking.live().filter {
            it !== own && it !in questions && WindowTracking.ownerOf(it.context) === activity
        }
    }

    private fun trees(windows: List<View>): Map<View, ViewNode?> = windows.associateWith { ViewNodes.scan(it) }

    suspend fun tree(format: String): Reply = main {
        val activity = front()
        val windows = windows(activity)
        val trees = trees(windows)
        val shown = windows.map { root -> trees[root]?.let { Targeting.shown(listOf(it), TreeJson.MAX_NODES) } ?: emptyList() }
        val numbering = Numbering()
        numbering.assign(shown.flatten())
        handles = (1..numbering.size).mapNotNull { n -> numbering.node(n)?.let { node -> (node as? ViewNode)?.view?.let { n to it } } }.toMap()
        when (format.lowercase()) {
            "json" -> Reply.Json(
                200,
                com.mobiinfer.demo.agent.AgentJson.write(
                    TreeJson.render(
                        windows.mapIndexed { index, root ->
                            TreeJson.Window(index, if (index == 0) "main" else "dialog", trees[root], root.width, root.height)
                        },
                    ) + mapOf(
                        "screen" to activity.javaClass.simpleName,
                        "dialogs" to (windows.size - 1),
                        "truncated" to ViewNodes.truncated,
                        "note" to "A view is named by id, by text, or by n from this tree. Menus and popups are not listed.",
                    ),
                ),
            )
            "text" -> {
                val text = buildString {
                    windows.forEachIndexed { index, root ->
                        if (index > 0) append("\n\n[Window ").append(index).append("]\n")
                        append(UiTree.dump(trees[root]))
                    }
                }
                Reply.Bytes(200, "text/plain; charset=utf-8", text.toByteArray(Charsets.UTF_8))
            }
            else -> throw Fault(400, "invalid_field", "format is json or text.", mapOf("field" to "format"))
        }
    }

    suspend fun click(id: String?, text: String?, node: Int?, long: Boolean): Map<String, Any?> = main {
        if (id == null && text == null && node == null) {
            throw Fault(400, "invalid_field", "Say which control: id, text or node.", mapOf("field" to "id"))
        }
        val activity = front()
        val trees = trees(windows(activity))
        val found = when {
            node != null -> handles[node]?.let(ViewNodes::single)
                ?: throw Fault(404, "not_found", "Node $node is not in the last tree; take another with GET /v1/screen/tree.")
            else -> Targeting.find(trees.values.mapNotNull { it }, id, text)
        } ?: throw Fault(
            404,
            "not_found",
            when {
                id != null -> "Nothing on screen is called $id."
                else -> "Nothing on screen shows \"$text\"."
            },
        )
        val target = Targeting.clickTarget(found) ?: throw Fault(409, "not_clickable", "That cannot be clicked.")
        val view = (target as ViewNode).view
        val handled = if (long) view.performLongClick() else view.performClick()
        mapOf(
            "clicked" to true,
            "handled" to handled,
            "long" to long,
            "id" to target.shortId,
            "class" to target.kind,
            "text" to target.text?.take(200),
            "window" to windows(activity).indexOfFirst { it === view.rootView }.coerceAtLeast(0),
        )
    }

    suspend fun type(id: String?, node: Int?, text: String, replace: Boolean): Map<String, Any?> = main {
        val activity = front()
        val roots = windows(activity)
        val trees = trees(roots).values.mapNotNull { it }
        val named = when {
            node != null -> handles[node]?.let(ViewNodes::single)
                ?: throw Fault(404, "not_found", "Node $node is not in the last tree; take another with GET /v1/screen/tree.")
            id != null -> Targeting.find(trees, id, null)
                ?: throw Fault(404, "not_found", "Nothing on screen is called $id.")
            else -> null
        }
        val editor = named?.let(Targeting::editTarget)
            ?: Targeting.focusedEditor(trees)
            ?: Targeting.editors(trees).singleOrNull()
            ?: throw Fault(404, "not_found", "There is no field to type into, or more than one: name it by id.")
        val field = (editor as ViewNode).view as? EditText
            ?: throw Fault(409, "not_editable", "That does not take text.")
        if (replace) field.setText(text) else field.append(text)
        field.setSelection(field.text?.length ?: 0)
        mapOf("typed" to text.length, "replaced" to replace, "id" to editor.shortId, "class" to editor.kind)
    }

    suspend fun scroll(direction: String, node: Int?): Map<String, Any?> = main {
        val activity = front()
        val from = node?.let { handles[it] } ?: activity.window.decorView
        val list = listAround(from) ?: listUnder(activity.window.decorView)
            ?: throw Fault(409, "nothing_to_scroll", "There is no list to scroll there.")
        when (direction.lowercase()) {
            "down" -> list.scrollBy(0, (list.height * 0.8f).toInt().coerceAtLeast(1))
            "up" -> list.scrollBy(0, -(list.height * 0.8f).toInt().coerceAtLeast(1))
            "bottom" -> list.scrollToPosition(((list.adapter?.itemCount ?: 1) - 1).coerceAtLeast(0))
            "top" -> list.scrollToPosition(0)
            else -> throw Fault(400, "invalid_field", "direction is up, down, top or bottom.", mapOf("field" to "direction"))
        }
        mapOf("scrolled" to direction.lowercase(), "id" to ViewNodes.shortIdOf(list), "items" to list.adapter?.itemCount)
    }

    /** A touch drawn in the app's own window, from one point to another; the coordinates are on the screen, as a tree gives them. */
    suspend fun gesture(x1: Int, y1: Int, x2: Int, y2: Int, milliseconds: Int): Map<String, Any?> = main {
        val activity = front()
        val windows = windows(activity)
        val target = windows.last()
        val place = IntArray(2)
        target.getLocationOnScreen(place)
        val downAt = SystemClock.uptimeMillis()
        val steps = (milliseconds / 16).coerceIn(1, 120)
        fun event(action: Int, x: Int, y: Int, at: Long): MotionEvent =
            MotionEvent.obtain(downAt, at, action, (x - place[0]).toFloat(), (y - place[1]).toFloat(), 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
        target.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, x1, y1, downAt))
        for (step in 1 until steps) {
            val share = step.toFloat() / steps
            target.dispatchTouchEvent(
                event(
                    MotionEvent.ACTION_MOVE,
                    x1 + ((x2 - x1) * share).toInt(),
                    y1 + ((y2 - y1) * share).toInt(),
                    downAt + milliseconds.toLong() * step / steps,
                ),
            )
        }
        val up = event(MotionEvent.ACTION_UP, x2, y2, downAt + milliseconds)
        target.dispatchTouchEvent(up)
        up.recycle()
        mapOf("drawn" to true, "from" to listOf(x1, y1), "to" to listOf(x2, y2), "milliseconds" to milliseconds, "window" to (windows.size - 1))
    }

    suspend fun back(): Map<String, Any?> = main {
        val activity = front()
        // Any screen of this app is an AppCompat one; `onBackPressed` is the way for anything else.
        (activity as? OnBackPressedDispatcherOwner)?.onBackPressedDispatcher?.onBackPressed() ?: activity.onBackPressed()
        mapOf("back" to true)
    }

    /** The app's window as a picture, its long edge at most [maxEdge] pixels, with its dialogs drawn over it. */
    suspend fun screenshot(maxEdge: Int): Reply.Bytes {
        val activity = front()
        return main {
            val decor = activity.window.decorView
            if (decor.width <= 0 || decor.height <= 0) throw Fault(409, "not_drawn", "The screen has not been drawn yet.")
            val scale = (maxEdge.toFloat() / maxOf(decor.width, decor.height)).coerceAtMost(1f)
            val bitmap = Bitmap.createBitmap(
                (decor.width * scale).toInt().coerceAtLeast(1),
                (decor.height * scale).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            // What the compositor drew, with every surface in it; the view drawing itself only where that cannot be had.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !copyWindow(activity, bitmap)) {
                val canvas = Canvas(bitmap)
                canvas.scale(scale, scale)
                decor.draw(canvas)
            }
            val dialogs = windows(activity).drop(1)
            if (dialogs.isNotEmpty()) {
                val canvas = Canvas(bitmap)
                canvas.scale(scale, scale)
                canvas.drawColor(0x66000000)
                val own = IntArray(2)
                decor.getLocationOnScreen(own)
                for (root in dialogs) {
                    val at = IntArray(2)
                    root.getLocationOnScreen(at)
                    canvas.save()
                    canvas.translate((at[0] - own[0]).toFloat(), (at[1] - own[1]).toFloat())
                    runCatching { root.draw(canvas) }
                    canvas.restore()
                }
            }
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
            bitmap.recycle()
            Reply.Bytes(200, "image/png", out.toByteArray())
        }
    }

    private suspend fun copyWindow(activity: Activity, bitmap: Bitmap): Boolean =
        suspendCancellableCoroutine { continuation ->
            try {
                PixelCopy.request(activity.window, bitmap, { result ->
                    if (continuation.isActive) continuation.resume(result == PixelCopy.SUCCESS)
                }, Handler(Looper.getMainLooper()))
            } catch (_: Exception) {
                if (continuation.isActive) continuation.resume(false)
            }
        }

    /** The list [view] is in, or the one it is. */
    private fun listAround(view: View): RecyclerView? {
        var at: View? = view
        while (at != null) {
            if (at is RecyclerView) return at
            at = at.parent as? View
        }
        return null
    }

    private fun listUnder(root: View): RecyclerView? {
        if (root is RecyclerView) return root
        if (root !is ViewGroup) return null
        for (index in 0 until root.childCount) {
            listUnder(root.getChildAt(index))?.let { return it }
        }
        return null
    }

    /** The assistant's bubble on or off, as its switch in Settings does it. */
    suspend fun bubble(context: Context, on: Boolean): Map<String, Any?> {
        ModelPrefsStore.setAssistantBubbleEnabled(context, on)
        withContext(Dispatchers.Main) { AssistantBubbleService.sync(context) }
        return mapOf("bubble" to on)
    }
}
