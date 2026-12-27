package com.mobiinfer.demo.control

import com.mobiinfer.demo.agent.AgentJson
import java.net.URLDecoder
import java.util.Locale

/** The fields of a request's body, read by name and checked on the way out. */
internal class Fields(val raw: Map<String, Any?>) {

    companion object {
        /** An empty body is an empty object; anything that is not an object is refused. */
        const val MAX_TEXT = 2_000

        fun of(text: String): Fields {
            if (text.isBlank()) return Fields(emptyMap())
            val parsed = try {
                AgentJson.parseObject(text)
            } catch (e: IllegalArgumentException) {
                throw Fault(400, "invalid_json", "The body is not a JSON object.")
            }
            return Fields(parsed)
        }
    }

    private fun fail(what: String, name: String): Nothing = throw Fault(400, "invalid_field", what, mapOf("field" to name))

    /** A text field that must be there, not empty and not longer than [max]. */
    fun text(name: String, max: Int = MAX_TEXT): String {
        val value = raw[name] ?: fail("The field \"$name\" is missing.", name)
        val text = value as? String ?: fail("The field \"$name\" must be text.", name)
        if (text.isBlank()) fail("The field \"$name\" is empty.", name)
        if (text.length > max) fail("The field \"$name\" is longer than $max characters.", name)
        return text
    }

    fun optText(name: String, max: Int = MAX_TEXT): String? {
        val value = raw[name] ?: return null
        val text = value as? String ?: fail("The field \"$name\" must be text.", name)
        if (text.length > max) fail("The field \"$name\" is longer than $max characters.", name)
        return text
    }

    fun bool(name: String): Boolean {
        val value = raw[name] ?: fail("The field \"$name\" is missing.", name)
        return value as? Boolean ?: fail("The field \"$name\" must be true or false.", name)
    }

    fun optBool(name: String): Boolean? {
        val value = raw[name] ?: return null
        return value as? Boolean ?: fail("The field \"$name\" must be true or false.", name)
    }

    fun optInt(name: String, min: Int, max: Int): Int? {
        val value = raw[name] ?: return null
        val number = when (value) {
            is Long -> value
            is Int -> value.toLong()
            is Double -> if (value % 1.0 == 0.0) value.toLong() else null
            else -> null
        } ?: fail("The field \"$name\" must be a whole number.", name)
        if (number < min || number > max) fail("The field \"$name\" must be between $min and $max.", name)
        return number.toInt()
    }

    fun nested(name: String): Map<String, Any?>? {
        val value = raw[name] ?: return null
        val map = value as? Map<*, *> ?: fail("The field \"$name\" must be an object.", name)
        return map.entries.associate { (key, entry) -> key.toString() to entry }
    }
}

/** A request matched to a route: what it asked, the path's parameters, and its body. */
internal class ControlCall(val request: ControlRequest, val params: Map<String, String>) {
    operator fun get(name: String): String = params[name] ?: throw Fault(500, "internal", "No such parameter.")

    fun query(name: String): String? = request.query[name]

    /** A whole number from the query string, [default] when it is not there. */
    fun int(name: String, min: Int, max: Int, default: Int): Int {
        val raw = request.query[name] ?: return default
        val number = raw.toIntOrNull() ?: throw Fault(400, "invalid_field", "The query field \"$name\" must be a whole number.", mapOf("field" to name))
        if (number < min || number > max) throw Fault(400, "invalid_field", "The query field \"$name\" must be between $min and $max.", mapOf("field" to name))
        return number
    }

    val body: Fields by lazy { Fields.of(request.text) }
}

/**
 * The control endpoint's routes: which request reaches which part of the
 * world, and the status each answer carries. Pure, so that every route and
 * every refusal is tried on the JVM; it is also the listener's backend, and
 * it keeps the audit of what went through.
 */
internal class ControlRoutes(
    private val world: ControlWorld,
    private val audit: ControlAudit? = null,
    /** What a live stream is fed from; null while there is nothing to stream. */
    private val probe: (() -> ControlHub.Probe?)? = null,
) : ControlBackend {

    private class Route(val method: String, val path: List<String>, val run: suspend (ControlCall) -> Any?)

    override suspend fun handle(request: ControlRequest): Reply {
        val started = System.currentTimeMillis()
        val reply = try {
            route(request)
        } catch (e: Fault) {
            // A refused change is worth a line as much as a made one; a read that found nothing is not.
            if (request.method != "GET" || e.status >= 500) {
                audit?.request(request.method, request.path, e.status, System.currentTimeMillis() - started)
            }
            throw e
        }
        // Nothing is written down about a read: the audit is of what the endpoint did, not of what was looked at.
        if (request.method != "GET") audit?.request(request.method, request.path, statusOf(reply), System.currentTimeMillis() - started)
        return reply
    }

    override suspend fun stream(request: ControlRequest, write: suspend (text: String) -> Unit) {
        val source = probe?.invoke()
        if (source == null) {
            write(eventLine("error", AgentJson.write(mapOf("error" to mapOf("code" to "unavailable", "message" to "Nothing can be streamed right now.")))))
            return
        }
        write("retry: 2000\n\n")
        val topics = request.query["topics"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        ControlHub(source).stream(topics) { event, data -> write(eventLine(event, data)) }
    }

    private suspend fun route(request: ControlRequest): Reply {
        val path = request.path.split('/').filter { it.isNotEmpty() }.map { decode(it) }
        val method = request.method.uppercase(Locale.ROOT)
        val here = table.filter { route -> route.path.size == path.size && route.path.indices.all { i -> parameter(route.path[i]) != null || route.path[i] == path[i] } }
        if (here.isEmpty()) throw Fault(404, "not_found", "There is no route ${request.method} ${request.path}.")
        val route = here.firstOrNull { it.method == method }
            ?: throw Fault(405, "method_not_allowed", "${request.method} is not allowed on ${request.path}.", mapOf("allow" to here.joinToString(", ") { it.method }))
        val params = LinkedHashMap<String, String>()
        route.path.indices.forEach { i -> parameter(route.path[i])?.let { params[it] = path[i] } }
        val out = route.run(ControlCall(request, params))
        return when (out) {
            is Reply -> out
            else -> Reply.Json(if (method == "GET") 200 else 202, AgentJson.write(out))
        }
    }

    private fun parameter(segment: String): String? =
        if (segment.startsWith("{") && segment.endsWith("}")) segment.substring(1, segment.length - 1) else null

    private fun decode(segment: String): String = runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrDefault(segment)

    private fun statusOf(reply: Reply): Int = when (reply) {
        is Reply.Json -> reply.status
        is Reply.Bytes -> reply.status
        Reply.Stream -> 200
    }

    private fun route(method: String, path: String, run: suspend (ControlCall) -> Any?) =
        Route(method, path.split('/'), run)

    private val table = listOf(
        route("GET", "v1/inspect") {
            AppInspection(world, world, world, world, world).inspect(it.query("component"), it.int("watchMs", 0, 3000, 0))
        },
        route("GET", "v1/timeline") { AppTimeline.read(it.int("limit", 1, 64, 16)) },
        route("GET", "v1/agent/context") { world.agentContext(it.query("conversation"), it.query("trace")) },
        route("GET", "v1/state") { world.state() },
        route("GET", "v1/engine") { world.engine() },
        route("GET", "v1/calls") { mapOf("calls" to world.calls(it.int("limit", 1, 200, 20))) },
        route("POST", "v1/engine/load") { world.engineLoad(it.body.optText("id", 200)) },
        route("POST", "v1/engine/unload") { world.engineUnload() },
        route("POST", "v1/engine/cancel") { world.engineCancel() },
        route("POST", "v1/engine/context/clear") { world.engineClearContext() },
        route("GET", "v1/models") { world.models() },
        route("POST", "v1/models/select") { world.modelSelect(it.body.text("id", 200)) },

        route("GET", "v1/conversations") { world.conversations() },
        route("POST", "v1/conversations") { world.conversationCreate() },
        route("GET", "v1/conversations/{id}") { world.conversation(it["id"]) },
        route("PATCH", "v1/conversations/{id}") { world.conversationRename(it["id"], it.body.text("title", 300)) },
        route("DELETE", "v1/conversations/{id}") { world.conversationDelete(it["id"]) },
        route("POST", "v1/conversations/{id}/open") { world.conversationOpen(it["id"]) },
        route("POST", "v1/chat") {
            world.chatSend(
                conversation = it.body.optText("conversation", 200),
                text = it.body.text("text", MAX_MESSAGE),
                via = it.body.optText("via", 20) ?: "auto",
            )
        },
        route("POST", "v1/stop") { world.stop() },

        route("GET", "v1/agent/run") { world.agentRun() },
        route("GET", "v1/agent/events") { world.agentEvents(it.int("limit", 1, 100, 20), it.query("conversation")) },
        route("GET", "v1/agent/trace") { world.agentTrace(it.query("conversation"), it.query("trace"), it.int("limit", 1, 96, 20)) },
        route("GET", "v1/agent/tools") { world.agentTools() },
        route("GET", "v1/agent/prompt") { world.agentPrompt() },
        route("PUT", "v1/agent/prompt") { world.agentSetPrompt(it.body.text("text", MAX_PROMPT), it.body.optBool("append") ?: false) },
        route("POST", "v1/agent/steer") { world.agentSteer(it.body.text("text", MAX_MESSAGE)) },
        route("POST", "v1/agent/abort") { world.agentAbort() },
        route("POST", "v1/agent/call") { world.agentCall(it.body.text("tool", 100), it.body.nested("args") ?: emptyMap()) },
        route("POST", "v1/agent/tools/load") { world.agentLoadToolGroup(it.body.text("group", 40)) },

        route("GET", "v1/decisions") { world.decisions() },
        route("PATCH", "v1/decisions/{name}") { world.decisionSetEnabled(it["name"], it.body.bool("on")) },
        route("POST", "v1/decisions/{name}/try") { world.decisionTry(it["name"], it.body.text("kind", 40), it.body.text("text", MAX_MESSAGE)) },
        route("GET", "v1/consents") { world.consents() },
        route("PATCH", "v1/consents/{capability}") { world.consentSet(it["capability"], it.body.text("consent", 20)) },
        route("GET", "v1/questions") { world.questions() },
        route("POST", "v1/questions/{id}/answer") { world.questionAnswer(it["id"], it.body.text("choice", 4_000)) },

        route("GET", "v1/settings") { world.settings() },
        route("PATCH", "v1/settings") { world.settingsPatch(it.body.raw) },
        route("GET", "v1/servers") { world.servers() },
        route("POST", "v1/servers/{which}") {
            world.serverSet(
                which = it["which"],
                on = it.body.optBool("on"),
                port = it.body.optInt("port", 1, 65_535),
                lan = it.body.optBool("lan"),
                key = it.body.optText("key", 300),
                open = it.body.optBool("open") ?: false,
            )
        },
        route("GET", "v1/logs") { world.logs(it.query("source") ?: "runtime", it.int("limit", 1, 2_000, 200), it.query("q")) },

        route("GET", "v1/screen") { world.screen() },
        route("GET", "v1/screen/tree") { world.screenTree(it.query("format") ?: "json") },
        route("GET", "v1/screen/screenshot") { world.screenScreenshot(it.int("maxEdge", 160, 2_160, 1_080)) },
        route("POST", "v1/screen/open") { world.screenOpen(it.body.text("screen", 40), it.body.optText("conversation", 200)) },
        route("POST", "v1/screen/click") {
            world.screenClick(
                id = it.body.optText("id", 200),
                text = it.body.optText("text", 400),
                node = it.body.optInt("node", 1, 100_000),
                long = it.body.optBool("long") ?: false,
            )
        },
        route("POST", "v1/screen/type") {
            world.screenType(
                id = it.body.optText("id", 200),
                node = it.body.optInt("node", 1, 100_000),
                text = it.body.text("text", MAX_MESSAGE),
                replace = it.body.optBool("replace") ?: true,
            )
        },
        route("POST", "v1/screen/scroll") { world.screenScroll(it.body.text("direction", 20), it.body.optInt("node", 1, 100_000)) },
        route("POST", "v1/screen/gesture") {
            world.screenGesture(
                x1 = it.body.optInt("x1", 0, 20_000) ?: 0,
                y1 = it.body.optInt("y1", 0, 20_000) ?: 0,
                x2 = it.body.optInt("x2", 0, 20_000) ?: 0,
                y2 = it.body.optInt("y2", 0, 20_000) ?: 0,
                milliseconds = it.body.optInt("milliseconds", 10, 5_000) ?: 300,
            )
        },
        route("POST", "v1/screen/back") { world.screenBack() },
        route("POST", "v1/screen/bubble") { world.screenBubble(it.body.bool("on")) },

        route("GET", "v1/control") { world.control() },
        route("GET", "v1/control/audit") { world.controlAudit(it.int("limit", 1, 500, 100)) },
        route("POST", "v1/control/rotate") { world.controlRotate() },
        route("POST", "v1/control/off") { world.controlOff() },
    )

    companion object {
        /** A message, as the composer takes it, and the prompt, as `AgentPrompt.MAX_CHARS` caps it. */
        const val MAX_MESSAGE = 64_000
        const val MAX_PROMPT = 24_000
    }
}
