package com.mobiinfer.demo.agent.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.color.MaterialColors
import com.mobiinfer.demo.R
import com.mobiinfer.demo.agent.AgentJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Shows the panels the agent designs, each in a WebView of its own inside
 * the card of the tool call that made it.
 *
 * A panel's page is never more than a sandbox: it is handed to a host page
 * of the app's own, which relays a few checked requests ([UiPanelPolicy])
 * between it and the app, and fetches nothing from the network. The bridge
 * to the app exists in the host page alone.
 *
 * A WebView lives only while its card is on screen, and no more than
 * [MAX_LIVE] of them exist at once: the oldest is let go for a newer one,
 * and its card offers to show it again.
 *
 * All the while, each panel has a [PanelRecord] of what it said and asked,
 * which the agent reads to debug what it designed; while the panel is on
 * screen, the agent can also probe its page through the same host.
 */
class UiPanels(
    context: Context,
    private val send: (String) -> Unit,
    private val callTool: suspend (name: String, args: Map<String, Any?>) -> String?,
    /** Asks for a card whose panel was let go to be drawn again. */
    private val again: (ViewGroup) -> Unit,
    /** What a panel that asked for the feed is given, as JSON; null when this app has nothing to feed it with. */
    private val feed: (suspend () -> String?)? = null,
) {
    private class Live(val view: WebView, val container: ViewGroup, val panel: UiPanel, val callId: String, val record: PanelRecord) {
        var loaded = false
        var calls = 0
        var lastSend = 0L

        /** The push of the feed to this page while it asked for it; null when there is none going. */
        var feeding: Job? = null

        /**
         * Probes of the page sent and not yet answered, by id. They are asked
         * for from the thread the agent's tool runs on, and answered or given
         * up on from the main thread.
         */
        val waiting = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    }

    private val context: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val live = ArrayList<Live>()
    private val nextProbeId = AtomicLong(1_000_000L)

    /** The app's own page, read once; null when it is not where it should be, which every card then says. */
    private val hostPage: ByteArray? by lazy {
        try {
            context.assets.open(HOST_ASSET).use { it.readBytes() }
        } catch (e: IOException) {
            Log.w(TAG, "The panel's host page is missing: $HOST_ASSET")
            null
        }
    }

    /** What panels saved of themselves, by the call that showed them; for as long as the app runs. */
    private val memory = HashMap<String, String>()

    /** How many panels have a WebView right now. */
    val shown: Int get() = live.size

    /** Shows [panel] in [container], as the panel of the tool call [callId]. */
    fun show(container: ViewGroup, panel: UiPanel, callId: String) {
        val showing = live.firstOrNull { it.container === container }
        // Drawn again while it is on screen, as when the card is tapped open: the same page stays.
        if (showing != null && showing.panel == panel && showing.callId == callId) return
        // The same page live elsewhere, as when it moves from its card to the stage, or from a card being
        // redrawn into a new holder: that one goes first, and counts for nothing against [MAX_LIVE].
        live.firstOrNull { it.panel == panel && it.callId == callId }?.let { release(it.container) }
        release(container)
        while (live.size >= MAX_LIVE) evict(live[0])
        container.removeAllViews()
        val record = PanelRecords.open(callId, panel)
        // Without the port nothing reaches a panel's page, and nothing comes back from it.
        val view = make(panel, record)
        if (view == null) {
            record.failed("This WebView cannot show a panel's page")
            placeholder(container, R.string.ui_panel_failed)
            return
        }
        val entry = Live(view, container, panel, callId, record)
        live += entry
        container.addView(entry.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        entry.view.loadUrl(hostPageUrl())
    }

    /** The card of [container] is going off screen: its WebView goes with it. */
    fun release(container: ViewGroup) {
        val index = live.indexOfFirst { it.container === container }
        if (index < 0) return
        val entry = live.removeAt(index)
        entry.record.released()
        refuse(entry, WENT_AWAY)
        destroy(entry.view)
    }

    /**
     * Lets go of a panel's WebView while its card stays where it is: the page
     * cannot be looked into until the card is drawn again, which it offers.
     * [why], when the agent had no part in it, goes in the panel's record.
     */
    private fun evict(entry: Live, why: String? = null) {
        live.remove(entry)
        if (why != null) entry.record.console("log", why)
        entry.record.released()
        refuse(entry, WENT_AWAY)
        destroy(entry.view)
        placeholder(entry.container, R.string.ui_panel_hidden)
    }

    /**
     * Lets go of every panel on screen, for the model to have their memory.
     * Called from whatever thread the model's request failed on.
     */
    fun letGoOfAll() {
        scope.launch {
            for (entry in live.toList()) {
                evict(entry, "The panel was let go of to free memory for the model: show it again with render_ui")
            }
        }
    }

    private fun onMessage(entry: Live, message: String?, reply: JavaScriptReplyProxy) {
        val text = message ?: return
        val call = runCatching { UiPanelPolicy.read(text) }.getOrNull() ?: return
        // A probe's answer: it ends the probe, and nothing goes back for it.
        if (call.request is UiPanelPolicy.Request.Inspected) {
            entry.waiting.remove(call.id)?.complete(text)
            return
        }
        Log.d(TAG, "Panel asked: ${text.take(200)}")
        entry.calls++
        if (entry.calls > UiPanelPolicy.MAX_CALLS) {
            entry.record.asked(PanelRecord.describe(call.request), UiPanelPolicy.TOO_MANY)
            reply(reply, UiPanelPolicy.reply(call.id, null, UiPanelPolicy.TOO_MANY))
            return
        }
        scope.launch {
            // A tool that fails says so to the page, as it would to the model: a search with no network or no key,
            // a recall with nothing to look for. It is the tool's own message, which keeps a key out of it.
            val (value, error) = try {
                answer(entry, call.request, reply)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null to (e.message?.takeIf { it.isNotBlank() } ?: "The tool failed")
            }
            entry.record.asked(PanelRecord.describe(call.request), error ?: value ?: "null")
            reply(reply, UiPanelPolicy.reply(call.id, value, error))
        }
    }

    /** True when it was posted: the panel was still there to be answered. */
    private fun reply(reply: JavaScriptReplyProxy, json: String): Boolean = try {
        reply.postMessage(json)
        true
    } catch (_: Exception) {
        // The panel was let go of while it waited for its answer.
        false
    }

    /**
     * Pushes the feed to the page about every two seconds, for as long as
     * the panel is shown and asks for it; it ends by itself when the page is gone.
     */
    private fun pushFeed(entry: Live, reply: JavaScriptReplyProxy): Job {
        val job = scope.launch {
            try {
                while (isActive) {
                    val snapshot = runCatching { withContext(Dispatchers.Default) { feed?.invoke() } }.getOrNull() ?: break
                    if (!reply(reply, UiPanelPolicy.feed(snapshot))) break
                    delay(UiPanelPolicy.FEED_EVERY_MILLIS)
                }
            } finally {
                // Not over a newer feed that took this one's place.
                if (entry.feeding == coroutineContext[Job]) entry.feeding = null
            }
        }
        entry.feeding = job
        return job
    }

    private suspend fun answer(
        entry: Live,
        request: UiPanelPolicy.Request,
        reply: JavaScriptReplyProxy,
    ): Pair<String?, String?> = when (request) {
        is UiPanelPolicy.Request.Send -> {
            val now = SystemClock.uptimeMillis()
            if (now - entry.lastSend < UiPanelPolicy.SEND_GAP_MILLIS) {
                null to UiPanelPolicy.TOO_SOON
            } else {
                entry.lastSend = now
                send(request.text)
                "sent" to null
            }
        }

        is UiPanelPolicy.Request.CallTool ->
            callTool(request.name, request.args)?.let { it to null } ?: (null to UiPanelPolicy.NOT_CALLABLE)

        UiPanelPolicy.Request.GetState -> memory[entry.callId] to null

        // One feed to a panel. Asked for again while it goes, it starts over rather than doubling.
        UiPanelPolicy.Request.Subscribe -> if (feed == null) {
            null to UiPanelPolicy.NO_FEED
        } else {
            entry.feeding?.cancel()
            pushFeed(entry, reply)
            "ok" to null
        }

        UiPanelPolicy.Request.Unsubscribe -> {
            entry.feeding?.cancel()
            entry.feeding = null
            "ok" to null
        }

        is UiPanelPolicy.Request.SetState -> {
            memory[entry.callId] = request.state
            entry.record.savedState = request.state
            "ok" to null
        }

        is UiPanelPolicy.Request.Inspected -> null to "A probe's answer is not a request"
    }

    /** The app's way into a panel's page while it is on screen: a probe goes through the host, and the page's answer ends it. */
    private inner class LiveProbe(private val entry: Live) : PanelRecord.Probe {
        override suspend fun inspect(kind: String, expression: String?): PanelRecord.Probe.Outcome {
            val id = nextProbeId.incrementAndGet()
            val answer = CompletableDeferred<String>()
            entry.waiting[id] = answer
            val reached = withContext(Dispatchers.Main) {
                if (live.none { it === entry }) return@withContext false
                entry.view.evaluateJavascript("window.__mobiInspect(${UiPanelPolicy.inspect(id, kind, expression)})", null)
                true
            }
            if (!reached) return PanelRecord.Probe.Outcome.Refused(WENT_AWAY)
            val text = try {
                withTimeout(PROBE_TIMEOUT_MS) { answer.await() }
            } catch (e: TimeoutCancellationException) {
                return PanelRecord.Probe.Outcome.Refused(
                    "The panel did not answer in ${PROBE_TIMEOUT_MS / 1000} s: its page may still be loading, " +
                        "it has stopped listening to its host, or code run in it never ended",
                )
            } finally {
                // Answered, given up on, or the run was stopped: an answer from now on is dropped.
                entry.waiting.remove(id)
            }
            val inspected = UiPanelPolicy.read(text)?.request as? UiPanelPolicy.Request.Inspected
                ?: return PanelRecord.Probe.Outcome.Refused("The panel's answer was not one the app can read")
            return if (inspected.ok) {
                PanelRecord.Probe.Outcome.Value(inspected.value ?: "null")
            } else {
                PanelRecord.Probe.Outcome.Refused(inspected.error ?: "The page would not answer")
            }
        }
    }

    /** Ends the probes [entry] was waiting on: the page is in no state to answer them. */
    private fun refuse(entry: Live, reason: String) {
        // The page is in no state to be fed either.
        entry.feeding?.cancel()
        for ((id, waiting) in entry.waiting) {
            waiting.complete(AgentJson.write(mapOf("kind" to "inspected", "id" to id, "ok" to false, "error" to reason)))
        }
        entry.waiting.clear()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun make(panel: UiPanel, record: PanelRecord): WebView? {
        // The port is what the host page has of the app; a WebView without it cannot show a panel.
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return null
        val view = WebView(context)
        with(view.settings) {
            // The page is code the model wrote; it runs in a sandbox with nothing behind it.
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            databaseEnabled = false
            domStorageEnabled = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_NO_CACHE
            mediaPlaybackRequiresUserGesture = true
        }
        view.setBackgroundColor(Color.TRANSPARENT)
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // The panel's page has no network: the host page alone is served, from the app's assets.
                val url = request.url
                if (hostAssetPath(url.scheme, url.host, url.path) == null) return blocked()
                val page = hostPage ?: return blocked()
                return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(page))
            }

            // A link or a form in a panel takes the host page nowhere.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) =
                notLoaded(view, request)

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) =
                notLoaded(view, request)

            override fun onPageFinished(view: WebView, url: String?) {
                val entry = live.firstOrNull { it.view === view } ?: return
                if (entry.loaded) return
                entry.loaded = true
                // The page as a string inside an object handed to the host's own function: nothing in it can get out of a string.
                // (WebView.postWebMessage does not reach the page's port object on Android.)
                view.evaluateJavascript("window.__mobiPage(${UiPanelPolicy.page(panel.html)})", null)
                Log.d(TAG, "Panel page handed to its host (${panel.html.length} characters)")
                entry.record.console("log", "Page handed to its host, ${panel.html.length} characters")
                // The page can be probed from the moment it counts as on screen.
                entry.record.probe = LiveProbe(entry)
                entry.record.handed()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // The WebView is not to be used again, and is not destroyed: only taken off screen.
                val index = live.indexOfFirst { it.view === view }
                if (index >= 0) {
                    val entry = live.removeAt(index)
                    entry.record.console("error", "The system killed the panel's renderer: the phone was short of memory")
                    entry.record.crashed()
                    refuse(entry, "The system killed the panel's renderer before it answered")
                    placeholder(entry.container, R.string.ui_panel_failed)
                }
                (view.parent as? ViewGroup)?.removeView(view)
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            // Nothing is asked of the user from inside a panel: not where it is, not what it may use.
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) = callback.invoke(origin, false, false)

            override fun onPermissionRequest(request: PermissionRequest) = request.deny()

            // What a page says of itself, refused dialogs included: the agent's way to see a panel go wrong.
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                val line = "${message.message().take(300)} (${message.sourceId()}:${message.lineNumber()})"
                Log.d(TAG, "Panel page: $line")
                live.firstOrNull { it.view === view }?.record?.console(level(message.messageLevel()), line)
                return true
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(view, "mobi", setOf("https://$DOMAIN")) { _, message, origin, isMainFrame, reply ->
                // The host page alone; a frame of it, whatever its origin looks like, is not answered.
                if (!isMainFrame || origin.scheme != "https" || origin.host != DOMAIN) return@addWebMessageListener
                val entry = live.firstOrNull { it.view === view } ?: return@addWebMessageListener
                onMessage(entry, message.data, reply)
            }
        }
        return view
    }

    private fun level(level: ConsoleMessage.MessageLevel): String = when (level) {
        ConsoleMessage.MessageLevel.ERROR -> "error"
        ConsoleMessage.MessageLevel.WARNING -> "warn"
        ConsoleMessage.MessageLevel.DEBUG -> "debug"
        ConsoleMessage.MessageLevel.TIP -> "tip"
        else -> "log"
    }

    /** The host page did not load: the card says so, and its WebView goes once this callback has returned. */
    private fun notLoaded(view: WebView, request: WebResourceRequest) {
        if (!request.isForMainFrame) return
        val index = live.indexOfFirst { it.view === view }
        if (index < 0) return
        val entry = live.removeAt(index)
        entry.record.failed("The panel's host page did not load")
        refuse(entry, "The panel's host page did not load")
        placeholder(entry.container, R.string.ui_panel_failed)
        Handler(Looper.getMainLooper()).post { destroy(view) }
    }

    private fun placeholder(container: ViewGroup, text: Int) {
        if (container.childCount == 1 && container.getChildAt(0) is TextView) return
        container.removeAllViews()
        val density = container.resources.displayMetrics.density
        container.addView(
            TextView(context).apply {
                setText(text)
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
                setTextColor(MaterialColors.getColor(container, com.google.android.material.R.attr.colorOnSurfaceVariant))
                contentDescription = context.getString(text)
                setOnClickListener { again(container) }
            },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
    }

    private fun destroy(view: WebView) {
        try {
            view.stopLoading()
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        } catch (_: Exception) {
        }
    }

    /** What any request other than the host page gets. */
    private fun blocked() =
        WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    companion object {
        private const val TAG = "MobiInferUi"
        const val DOMAIN = "appassets.androidplatform.net"
        const val PATH = "/agent-ui/"
        const val HOST_PAGE = "host.html"

        /** Where the app's own pages are among its assets. */
        const val ASSET_DIR = "agent-ui"

        /** The host page among them. */
        const val HOST_ASSET = "$ASSET_DIR/$HOST_PAGE"

        fun hostPageUrl(): String = "https://$DOMAIN$PATH$HOST_PAGE"

        /**
         * The asset behind what the panel's WebView asks for: the host page
         * when it is asked for exactly, else null. Nothing else is handed out,
         * whoever asks and whatever it looks like.
         */
        fun hostAssetPath(scheme: String?, host: String?, path: String?): String? =
            HOST_ASSET.takeIf { scheme == "https" && host == DOMAIN && path == "$PATH$HOST_PAGE" }

        /** How many panels may have a WebView at once; each is a process of its own on some phones. */
        const val MAX_LIVE = 2

        /**
         * How long a probe waits for the page to answer. The page itself gives a
         * promise two seconds to settle, after any time spent waiting for the
         * page to be ready, so this is set with room beyond both.
         */
        const val PROBE_TIMEOUT_MS = 5000L

        const val WENT_AWAY = "The panel went off screen before it answered"
    }
}
