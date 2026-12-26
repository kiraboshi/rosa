package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentToolResult

/**
 * What a panel may ask of the app, and how it asks. The panel's page runs
 * in a sandbox with no origin of its own, and never touches the app
 * directly: the host page hands over its requests as JSON, each of which is
 * checked here against the few kinds and sizes there are.
 */
object UiPanelPolicy {

    const val MAX_TEXT = 2000
    const val MAX_STATE = 8192
    /** The most one answer may be: a search's results as data still fit, and the host reads no more than [MAX_READ] at once. */
    const val MAX_REPLY = 8000

    /** How much one showing of a panel may ask of the app in all. */
    const val MAX_CALLS = 60

    /** Two messages from one panel are never sent closer together than this. */
    const val SEND_GAP_MILLIS = 1500L

    /** How often a panel that asked for the feed is given it, for as long as it is shown. */
    const val FEED_EVERY_MILLIS = 2000L

    const val NO_FEED = "This app has nothing to feed a panel with"

    /**
     * The tools a panel may call on its own: ones that only read. Each is the
     * tool the model calls, so whatever asks the user's leave still asks; none
     * of them changes the phone, and a search is a real one on the user's key.
     */
    val CALLABLE: Set<String> = setOf("calculator", "get_datetime", "get_device_info", "model_status", "recall", "web_search")

    const val NOT_CALLABLE = "That tool cannot be called from a panel"
    const val TOO_MANY = "This panel has asked too much; show it again to go on"
    const val TOO_SOON = "Wait a moment before sending again"

    /** The most that is read from the host at once, and so the most any request or answer can be. */
    const val MAX_READ = 16_000

    /** The most a probe's answer may be; the host cuts it there before it is sent. */
    const val MAX_PROBE = 12_000

    const val MAX_EXPRESSION = 2000

    /** What the app may ask of a panel's page, to show the agent what it designed. */
    object ProbeKind {
        /** The page describes itself: its texts, buttons and inputs with their positions. */
        const val TREE = "tree"

        /** An expression of the agent's is run in the page, and its value comes back. */
        const val EVAL = "eval"
    }

    sealed class Request {
        data class Send(val text: String) : Request()

        data class CallTool(val name: String, val args: Map<String, Any?>) : Request()

        object GetState : Request()

        data class SetState(val state: String) : Request()

        /** The page asks for the feed: what the engine is doing and whether a run is going, pushed until it lets go. */
        object Subscribe : Request()

        /** The page has had enough of the feed. */
        object Unsubscribe : Request()

        /**
         * The page's answer to a probe of it. It is no request: it only ends the
         * probe with its id. The page could send one unasked, by guessing the id;
         * that would only mislead the agent about its own page, as any page can.
         */
        data class Inspected(val ok: Boolean, val value: String?, val error: String?) : Request()
    }

    data class Call(val id: Long, val request: Request)

    /** What the page asked, or a probe's answer; null when it is not one of the few well-formed messages there are. */
    fun read(json: String): Call? {
        if (json.length > MAX_READ) return null
        val root = try {
            AgentJson.parseObject(json)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val id = (root["id"] as? Number)?.toLong() ?: return null
        val request = when (root["kind"]) {
            "send" -> (root["text"] as? String)?.takeIf { it.isNotBlank() && it.length <= MAX_TEXT }?.let { Request.Send(it) }
            "callTool" -> (root["name"] as? String)?.takeIf { it in CALLABLE }?.let { name ->
                Request.CallTool(name, (root["args"] as? Map<*, *>)?.mapKeys { it.key.toString() } ?: emptyMap())
            }
            "getState" -> Request.GetState
            "subscribe" -> Request.Subscribe
            "unsubscribe" -> Request.Unsubscribe
            "setState" -> (root["state"] as? String)?.takeIf { it.length <= MAX_STATE }?.let { Request.SetState(it) }
            "inspected" -> {
                val value = (root["value"] as? String)?.takeIf { it.length <= MAX_PROBE }
                val error = (root["error"] as? String)?.takeIf { it.length <= 300 }
                when {
                    root["ok"] == true && value != null -> Request.Inspected(ok = true, value = value, error = null)
                    root["ok"] == false && error != null -> Request.Inspected(ok = false, value = null, error = error)
                    else -> null
                }
            }

            else -> null
        }
        return request?.let { Call(id, it) }
    }

    /**
     * A probe of the page, as the host page takes it from the app through
     * `__mobiInspect`: the host relays it into the panel, and the page's
     * answer comes back on the port as kind "inspected" with the same id.
     */
    fun inspect(id: Long, kind: String, expression: String?): String =
        AgentJson.write(mapOf("id" to id, "kind" to kind, "expression" to expression?.take(MAX_EXPRESSION)))

    /**
     * What a panel is given for a tool's result: the data the tool keeps
     * beside its text, as JSON, where it has any; else the text the model reads.
     */
    fun forPanel(result: AgentToolResult): String = when (val data = result.details) {
        is Map<*, *>, is List<*> -> AgentJson.write(data)
        else -> result.text
    }

    /** The app's answer to the page's request [id]: a value, or why not. */
    fun reply(id: Long, value: String?, error: String?): String = buildMap {
        put("id", id)
        put("ok", error == null)
        if (error == null) put("value", value?.take(MAX_REPLY)) else put("error", error.take(200))
    }.let(AgentJson::write)

    /**
     * The page to show, as the host page takes it from the app: an object
     * handed to the host's own function, whose only key is "page". A request
     * has a kind and an answer an id, so neither is ever mistaken for it.
     */
    fun page(html: String): String = AgentJson.write(mapOf("page" to html))

    /**
     * The feed as the host page takes it from the app and hands to the panel:
     * the snapshot as one JSON text, which the page parses for itself.
     */
    fun feed(snapshot: String): String = AgentJson.write(mapOf("mobiFeed" to snapshot))
}
