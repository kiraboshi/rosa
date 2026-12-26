package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ToolExecutionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Runs the agent's plugins: every enabled plugin's script in an engine of
 * its own, and the tools the scripts registered as ordinary agent tools.
 *
 * Nothing changes while a turn runs. The tools are read between turns, when
 * [generation] has moved on since they were last read, so a plugin the agent
 * wrote in one turn is on offer in the next, and one that failed is gone.
 * A plugin whose script or manifest is broken is reported, never fatal.
 */
class PluginManager(
    private val store: PluginStore,
    private val engines: ScriptEngines,
    /** The bridge for a plugin, given what its manifest declared. */
    private val bridge: (PluginManifest) -> PluginBridge,
    /** Tool names the app's own tools have; a plugin's tool of the same name is left out. */
    private val reserved: () -> Set<String>,
    private val audit: AuditLog,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** A plugin whose script is running, and the tools it registered. */
    class Running internal constructor(
        val manifest: PluginManifest,
        internal val engine: ScriptEngine,
        internal val bridge: PluginBridge,
        val tools: List<AgentTool>,
        /** What was left out of it, and why; the rest is running. */
        val notes: List<String>,
    )

    /** A plugin that could not be run. */
    class Failure(val name: String, val problem: String)

    class Report(val plugins: List<Running>, val failures: List<Failure>)

    private val reloading = Mutex()

    @Volatile
    private var current: List<Running> = emptyList()

    @Volatile
    private var problems: List<Failure> = emptyList()

    @Volatile
    private var loaded = false

    /** Counts the times the tools changed; a reader remembers it to know when to read again. */
    @Volatile
    var generation: Int = 0
        private set

    /** The tools of every running plugin, in the order the plugins are named. */
    fun tools(): List<AgentTool> = current.flatMap { it.tools }

    /** The plugins that could not be run at the last reload. */
    fun failures(): List<Failure> = problems

    /** Every plugin that is running. */
    fun running(): List<Running> = current

    /** The plugin called [name] if it is running. */
    fun running(name: String): Running? = current.firstOrNull { it.manifest.name == name }

    /** Makes sure the plugins were read once. */
    suspend fun ensureLoaded() {
        if (!loaded) reload()
    }

    /** Reads every plugin again and swaps all of them over at once. The engines of before are closed after that. */
    suspend fun reload(): Report = reloading.withLock {
        val live = ArrayList<Running>()
        val failed = ArrayList<Failure>()
        for (name in store.names()) {
            val stored = store.read(name) ?: continue
            if (stored.disabled) continue
            try {
                live += run(stored)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += Failure(name, e.message ?: e.javaClass.simpleName)
                audit.record("plugin_failed", clock(), mapOf("plugin" to name, "problem" to (e.message ?: e.javaClass.simpleName)))
            }
        }
        val before = current
        current = live
        problems = failed
        loaded = true
        generation++
        before.forEach {
            it.bridge.reset()
            it.engine.close()
        }
        audit.record("reload", clock(), mapOf("running" to live.size, "failed" to failed.size))
        return Report(live, failed)
    }

    private suspend fun run(stored: StoredPlugin): Running {
        val manifest = PluginManifests.parse(stored.manifest)
        require(manifest.name == stored.name) { "Its manifest names it \"${manifest.name}\", but its folder is \"${stored.name}\"" }
        require(stored.source.isNotBlank()) { "Its main.js is empty" }
        val pluginBridge = bridge(manifest)
        val engine = engines.create(pluginBridge)
        try {
            val registered = ArrayList<ScriptTool>()
            engine.load(stored.source) { registered += it }
            val taken = reserved()
            val names = HashSet<String>()
            val notes = ArrayList<String>()
            val tools = ArrayList<AgentTool>()
            for (tool in registered) {
                when {
                    tool.name in taken -> notes += "its tool ${tool.name} is one of the app's own and was left out"
                    !names.add(tool.name) -> notes += "it registered ${tool.name} twice; the first is used"
                    else -> tools += AgentTool(
                        name = tool.name,
                        label = tool.name,
                        description = tool.description,
                        parameters = tool.parameters,
                        // One at a time, as with the app's own tools that change something.
                        executionMode = ToolExecutionMode.SEQUENTIAL,
                        execute = {
                            val text = try {
                                engine.call(tool.name, AgentJson.write(args.raw))
                            } catch (e: CancellationException) {
                                // Only the run's own end is a cancellation; an engine closed under
                                // the call reports itself the same way, and is an error instead.
                                currentCoroutineContext().ensureActive()
                                throw IllegalArgumentException(
                                    "The plugin was reloaded while \"${tool.name}\" was running; call it again",
                                )
                            }
                            AgentToolResult.text(
                                if (text.isBlank()) "Done."
                                else text.take(MAX_RESULT) + if (text.length > MAX_RESULT) "\n[Cut short at $MAX_RESULT characters.]" else "",
                            )
                        },
                    )
                }
            }
            return Running(manifest, engine, pluginBridge, tools, notes)
        } catch (e: CancellationException) {
            pluginBridge.reset()
            engine.close()
            throw e
        } catch (e: Exception) {
            pluginBridge.reset()
            engine.close()
            throw IllegalArgumentException(e.message ?: "The script could not run", e)
        }
    }

    companion object {
        /** What one call gives the model: on a small context a long result crowds out everything else. */
        const val MAX_RESULT = 6000

        /** How long one tool of a plugin may take before it is stopped and the plugin marked failed. */
        const val TOOL_TIMEOUT_SECONDS = 60
    }
}
