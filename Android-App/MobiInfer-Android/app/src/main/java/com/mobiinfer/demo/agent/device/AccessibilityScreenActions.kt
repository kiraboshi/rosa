package com.mobiinfer.demo.agent.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.mobiinfer.demo.agent.ContentBlock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * [ScreenActions] through the accessibility service. Everything that touches
 * the service's view of the screen runs on the main thread; reading the
 * screen copies it into plain values at once, so what the model reads is one
 * moment of the screen and never holds the service.
 */
class AccessibilityScreenActions(private val service: AccessibilityService) : ScreenActions {

    private suspend fun <T> main(block: () -> T): T = withContext(Dispatchers.Main) { block() }

    override suspend fun root(): UiNode? = main {
        snapshotted = 0
        service.rootInActiveWindow?.let { snapshot(it, null) }
    }

    override suspend fun tree(): String = UiTree.dump(root())

    override suspend fun click(node: UiNode): String {
        // A label often sits inside the button that is clicked for it.
        val target = UiTree.clickTarget(node)
        val info = (target as? Node)?.info
        val done = info != null && main { info.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        // A node may call itself clickable and still leave the tap to a touch.
        return if (done) "Tapped ${UiTree.nameOf(node)}." else tap(target.centerX, target.centerY)
    }

    override suspend fun tap(x: Int, y: Int): String {
        gesture(TAP_MILLIS) { it.moveTo(x.toFloat(), y.toFloat()) }
        return "Tapped ($x, $y)."
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, milliseconds: Int): String {
        gesture(milliseconds.toLong()) {
            it.moveTo(x1.toFloat(), y1.toFloat())
            it.lineTo(x2.toFloat(), y2.toFloat())
        }
        return "Swiped from ($x1, $y1) to ($x2, $y2) in $milliseconds ms."
    }

    /** Draws a touch on the screen and waits until Android has carried it out. */
    private suspend fun gesture(milliseconds: Long, draw: (Path) -> Unit) {
        val stroke = GestureDescription.StrokeDescription(Path().also(draw), 0, milliseconds)
        val description = GestureDescription.Builder().addStroke(stroke).build()
        val completed = withContext(Dispatchers.Main) {
            withTimeoutOrNull(GESTURE_TIMEOUT_MILLIS + milliseconds) {
                suspendCancellableCoroutine<Boolean> { continuation ->
                    val callback = object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription) {
                            if (continuation.isActive) continuation.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription) {
                            if (continuation.isActive) continuation.resume(false)
                        }
                    }
                    try {
                        if (!service.dispatchGesture(description, callback, null) && continuation.isActive) continuation.resume(false)
                    } catch (_: Exception) {
                        if (continuation.isActive) continuation.resume(false)
                    }
                }
            }
        }
        if (completed != true) throw IllegalArgumentException("Android did not carry out the touch; the point may be off the screen.")
    }

    override suspend fun type(text: String): String = main {
        val field = fieldToTypeInto()
        if (field == null) {
            "No field on screen is ready for text. Tap the field with ui_click first."
        } else {
            // After what is there, as typing is; a password field is only ever given the new text.
            val before = if (field.isPassword) "" else field.text?.toString().orEmpty()
            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, before + text)
            }
            if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                "Typed ${text.length} characters into the field."
            } else {
                "The field would not take the text this way. It may be one that needs each key pressed; say so to the user."
            }
        }
    }

    override suspend fun action(name: String): String {
        val button = when (name) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> throw IllegalArgumentException("No such button: $name")
        }
        return if (main { service.performGlobalAction(button) }) "Pressed $name." else "Android did not carry out $name."
    }

    override suspend fun screenshot(): ContentBlock.Image? {
        // The service's own way of taking a picture exists from Android 11 on.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val result = withContext(Dispatchers.Main) {
            withTimeoutOrNull(SHOT_TIMEOUT_MILLIS) {
                suspendCancellableCoroutine<AccessibilityService.ScreenshotResult?> { continuation ->
                    val callback = object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            // A picture that comes after the question was given up on is let go of at once.
                            if (continuation.isActive) continuation.resume(screenshot) else screenshot.hardwareBuffer.close()
                        }

                        override fun onFailure(errorCode: Int) {
                            if (continuation.isActive) continuation.resume(null)
                        }
                    }
                    try {
                        service.takeScreenshot(Display.DEFAULT_DISPLAY, ContextCompat.getMainExecutor(service), callback)
                    } catch (_: Exception) {
                        if (continuation.isActive) continuation.resume(null)
                    }
                }
            }
        } ?: return null
        return withContext(Dispatchers.IO) { copyOf(result) }
    }

    /** The picture as a plain bitmap the model can be given; the screen's own buffer is let go of. */
    private fun copyOf(result: AccessibilityService.ScreenshotResult): ContentBlock.Image? {
        val buffer = result.hardwareBuffer
        val wrapped = try {
            Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
        } catch (_: Exception) {
            null
        }
        // A bitmap off the screen cannot be read as it is; it is copied into one that can.
        val plain = try {
            wrapped?.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Exception) {
            null
        }
        wrapped?.recycle()
        buffer.close()
        val image = ScreenShots.image(plain)
        plain?.recycle()
        return image
    }

    /** The field typed into: the one with the cursor, or the only one that is ready in the window in front. */
    private fun fieldToTypeInto(): AccessibilityNodeInfo? {
        service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }?.let { return it }
        val ready = ArrayList<AccessibilityNodeInfo>()

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > MAX_DEPTH || ready.size >= MAX_FIELDS) return
            if (node.isEditable && node.isVisibleToUser) ready += node
            for (index in 0 until node.childCount) node.getChild(index)?.let { walk(it, depth + 1) }
        }

        service.rootInActiveWindow?.let { walk(it, 0) }
        return ready.firstOrNull { it.isFocused } ?: ready.singleOrNull()
    }

    private var snapshotted = 0

    /** The node and what is under it as plain values, with the node itself kept for acting on it. */
    private fun snapshot(info: AccessibilityNodeInfo, parent: UiNode?): Node {
        val rect = Rect()
        info.getBoundsInScreen(rect)
        val children = ArrayList<UiNode>()
        val node = Node(
            info = info,
            viewId = info.viewIdResourceName?.takeIf { it.isNotBlank() },
            // What was typed as a password is nobody's to read.
            text = if (info.isPassword) null else info.text?.toString(),
            description = info.contentDescription?.toString(),
            clickable = info.isClickable,
            editable = info.isEditable,
            visible = info.isVisibleToUser && !rect.isEmpty,
            bounds = intArrayOf(rect.left, rect.top, rect.right, rect.bottom),
            parent = parent,
            children = children,
        )
        if (snapshotted < MAX_NODES) {
            for (index in 0 until info.childCount) {
                if (snapshotted++ >= MAX_NODES) break
                info.getChild(index)?.let { children += snapshot(it, node) }
            }
        }
        return node
    }

    private class Node(
        val info: AccessibilityNodeInfo,
        override val viewId: String?,
        override val text: String?,
        override val description: String?,
        override val clickable: Boolean,
        override val editable: Boolean,
        override val visible: Boolean,
        override val bounds: IntArray,
        override val parent: UiNode?,
        override val children: List<UiNode>,
    ) : UiNode

    private companion object {
        /** A tap is a touch that is gone before it could count as a press-and-hold. */
        const val TAP_MILLIS = 40L
        const val GESTURE_TIMEOUT_MILLIS = 10_000L
        const val SHOT_TIMEOUT_MILLIS = 5_000L
        const val MAX_DEPTH = 40
        const val MAX_FIELDS = 50

        /** How much of a screen is read at once; a screen with more than that has more than the model can use. */
        const val MAX_NODES = 1500
    }
}
