package com.mobiinfer.demo.agent.extend

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.JsObject
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.device.Capability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/** Makes [QuickJsScriptEngine]s: the engines the app runs plugins in. */
class QuickJsEngines : ScriptEngines {
    override fun create(bridge: PluginBridge): ScriptEngine = QuickJsScriptEngine(bridge)
}

/**
 * One plugin's script in a QuickJS runtime of its own: no files, no network,
 * a cap on memory, stack and script time, and the bridge as its only way out.
 *
 * A tool call is one evaluation. The library keeps that open until every
 * bridge call the script awaits has answered, and ends it when the caller is
 * cancelled, interrupting busy script on the way.
 */
internal class QuickJsScriptEngine(
    private val bridge: PluginBridge,
    /** How long one tool call may take in all, bridge calls included. */
    private val callTimeoutMillis: Long = PluginManager.TOOL_TIMEOUT_SECONDS * 1000L,
) : ScriptEngine {

    private var registration: ((ScriptTool) -> Unit)? = null

    // One thread: a plugin's calls take turns, and each engine stays with the thread it started on.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val quickJs: QuickJs = QuickJs.create(Dispatchers.Default.limitedParallelism(1)).apply {
        memoryLimit = MEMORY_BYTES
        maxStackSize = STACK_BYTES
        evaluationTimeoutMillis = SCRIPT_MILLIS
    }

    init {
        try {
            with(quickJs) {
                // console itself is made in the script, see the prelude: what a script prints
                // goes to the app's log, not to the model.
                function("__mobiLog") { args -> bridge.log(args.joinToString(" ") { show(it) }); null }
                define("mobi") {
                    // The script's execute function stays in the script; only the tool's
                    // description crosses, see [PRELUDE].
                    function("__register") { args -> register(args.firstOrNull()); null }
                    define("device") {
                        for ((module, methods) in DeviceBridge.METHODS.filter { it.capability in bridge.capabilities }.groupBy { it.module }) {
                            define(module) {
                                for (method in methods) {
                                    asyncFunction(method.method) { args -> toJs(bridge.device(module, method.method, arguments(args))) }
                                }
                            }
                        }
                    }
                    if (Capability.REFLECTION in bridge.capabilities) {
                        define("android") {
                            asyncFunction("construct") { args ->
                                toJs(bridge.android("construct", mapOf("class" to args.getOrNull(0), "args" to args.getOrNull(1))))
                            }
                            // A number is a handle the script was given; a class name is a static call.
                            fun target(args: Array<Any?>): Map<String, Any?> = (args.getOrNull(0) as? Number)
                                ?.let { mapOf("handle" to it) }
                                ?: mapOf("class" to args.getOrNull(0))

                            asyncFunction("call") { args ->
                                val target = target(args)
                                val call = if ("handle" in target) "call" else "call_static"
                                toJs(bridge.android(call, target + mapOf("method" to args.getOrNull(1), "args" to args.getOrNull(2))))
                            }
                            asyncFunction("field") { args ->
                                toJs(bridge.android("field", target(args) + mapOf("name" to args.getOrNull(1))))
                            }
                            asyncFunction("release") { args ->
                                toJs(bridge.android("release", mapOf("handle" to args.getOrNull(0))))
                            }
                        }
                    }
                    if (Capability.HTTP in bridge.capabilities) {
                        define("http") {
                            asyncFunction("request") { args -> toJs(bridge.http(arguments(args))) }
                        }
                    }
                    asyncFunction("wait") { args ->
                        delay(((args.firstOrNull() as? Number)?.toLong() ?: 0L).coerceIn(0L, MAX_WAIT_MILLIS))
                        null
                    }
                }
            }
        } catch (e: Exception) {
            quickJs.close()
            throw e
        }
    }

    override suspend fun load(code: String, register: (ScriptTool) -> Unit) {
        registration = register
        try {
            // In a function of its own: the plugin's variables stay out of the
            // global scope but live on in the tools it registered.
            quickJs.evaluate<Unit>(PRELUDE + "(function () {\n" + code + "\n})();\n", FILE)
        } catch (e: QuickJsException) {
            // The line is counted from the top of what the engine ran, prelude and all.
            val line = e.lineNumber?.let { it - PRELUDE_LINES - 1 }?.takeIf { it in 1..code.lines().size }
            throw IllegalArgumentException((line?.let { "$FILE, line $it: " } ?: "") + firstLine(e.message))
        }
    }

    override suspend fun call(name: String, arguments: String): String {
        // Who is asking: if that one is stopped while the call is going, what follows is the run's end, not an error.
        val caller = currentCoroutineContext()[Job]
        fun stillRunning(): Boolean = caller?.isActive == true
        return try {
            // Awaited here: on its own, what the evaluation amounts to is the promise itself.
            withTimeout(callTimeoutMillis) {
                quickJs.evaluate<String?>("(await mobi.__call(${AgentJson.quote(name)}, ${AgentJson.quote(arguments)}))", CALL_FILE)
            } ?: ""
        } catch (e: TimeoutCancellationException) {
            // The run itself going on, only the tool was too slow: an error, not the run's end.
            if (!stillRunning()) throw e
            throw IllegalArgumentException(tooLong(name))
        } catch (e: QuickJsException) {
            // A run stopped while the script was busy ends the way a failing script
            // does; only the run's own end goes on as that.
            if (!stillRunning()) throw CancellationException("The run was stopped", e)
            throw IllegalArgumentException(if (e is QuickJsInterruptedException) tooLong(name) else described(e))
        }
    }

    override fun close() = quickJs.close()

    private fun register(value: Any?) {
        val definition = value as? Map<*, *>
            ?: throw IllegalArgumentException("registerTool takes an object with name, description, parameters and execute")
        fun text(key: String): String = definition[key] as? String
            ?: throw IllegalArgumentException("registerTool: \"$key\" is missing or not a string")
        val name = text("name")
        val description = text("description")
        val parameters = plain(definition["parameters"]) ?: throw IllegalArgumentException("registerTool: \"parameters\" is missing")
        registration?.invoke(ScriptTool(name, description, AgentJson.write(parameters)))
    }

    private fun tooLong(name: String): String =
        "The tool \"$name\" ran too long and was stopped. A call may take at most ${callTimeoutMillis / 1000} seconds in all, " +
            "and at most ${SCRIPT_MILLIS / 1000} seconds of its own script time; have it do less, " +
            "or wait on mobi.device or mobi.wait instead of looping."

    /** What the script said, in one line, and the line of the plugin it happened at when that is known. */
    private fun described(error: QuickJsException): String {
        val head = firstLine(error.message)
        val line = FRAME.findAll(error.message.orEmpty() + "\n" + error.stack.orEmpty())
            .mapNotNull { where(it.groupValues[1].toInt()) }
            .firstOrNull()
        return if (line == null) head else "$head (line $line of the plugin)"
    }

    /** The line of the plugin a frame names; null for a frame in the engine's own code. */
    private fun where(frameLine: Int): Int? = (frameLine - PRELUDE_LINES - 1).takeIf { it >= 1 }

    private fun firstLine(text: String?): String =
        text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim() ?: "The script failed"

    /** The one object of arguments a call was given; an empty one when the script passed none. */
    private fun arguments(args: Array<Any?>): Map<String, Any?> = when (val first = args.firstOrNull()) {
        null -> emptyMap()
        is Map<*, *> -> first.entries.associate { (key, value) -> key.toString() to plain(value) }
        else -> throw IllegalArgumentException("Pass the tool's arguments as one object")
    }

    /** What a script sent, as plain maps and lists the app can read. */
    private fun plain(value: Any?): Any? = when (value) {
        is Map<*, *> -> value.entries.associate { (key, entry) -> key.toString() to plain(entry) }
        is List<*> -> value.map { plain(it) }
        else -> value
    }

    /**
     * What the bridge answered, as what the engine can hand a script. Maps
     * become plain objects: a bare map would arrive as a JavaScript Map.
     */
    private fun toJs(value: Any?): Any? = when (value) {
        is Map<*, *> -> JsObject(value.entries.associate { (key, entry) -> key.toString() to toJs(entry) })
        is List<*> -> value.map { toJs(it) }
        is Number -> if (value is Double || value is Float) value.toDouble() else value.toLong()
        is String, is Boolean, null -> value
        else -> value.toString()
    }

    private fun show(value: Any?): String = when (value) {
        null -> "null"
        is String -> value
        is Map<*, *> -> AgentJson.write(plain(value))
        is List<*> -> AgentJson.write(value)
        else -> value.toString()
    }

    companion object {
        const val FILE = "main.js"
        private const val CALL_FILE = "call.js"
        private const val MEMORY_BYTES = 32L * 1024 * 1024
        private const val STACK_BYTES = 512L * 1024
        private const val SCRIPT_MILLIS = 5_000L
        private const val MAX_WAIT_MILLIS = 30_000L

        /** A frame in the plugin's own code, as the engine reports it. */
        private val FRAME = Regex("""main\.js:(\d+):\d+""")

        /**
         * Runs before the plugin's own code. A tool's `execute` is kept in the
         * script; what crosses to the app is its name, description and schema.
         */
        private const val PRELUDE = """
globalThis.__mobi = globalThis.__mobi || { tools: {} };
__mobi.register = mobi.__register;
globalThis.console = { log: (...values) => __mobiLog(...values.map((value) => typeof value === "string" ? value : JSON.stringify(value))) };
mobi.registerTool = (definition) => {
  __mobi.register({ name: definition.name, description: definition.description, parameters: definition.parameters });
  __mobi.tools[definition.name] = definition.execute;
};
mobi.__call = async (name, argumentsAsJson) => {
  const run = __mobi.tools[name];
  if (typeof run !== "function") throw new Error("The plugin registered no tool named '" + name + "'.");
  const value = await run(JSON.parse(argumentsAsJson));
  if (value === undefined || value === null) return null;
  return typeof value === "string" ? value : JSON.stringify(value);
};

"""
        /** How many lines the prelude and the wrapper round the plugin take before its first. */
        private val PRELUDE_LINES = PRELUDE.count { it == '\n' }
    }
}
