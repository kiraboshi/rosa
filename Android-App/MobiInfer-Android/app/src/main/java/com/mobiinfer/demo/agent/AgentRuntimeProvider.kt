package com.mobiinfer.demo.agent

import kotlinx.coroutines.withContext
import com.mobiinfer.demo.agent.device.AgentAccessActivity
import rikka.shizuku.Shizuku
import com.mobiinfer.demo.monitor.EngineTelemetry
import com.mobiinfer.demo.control.ControlJson
import com.mobiinfer.demo.control.AppTimeline
import com.mobiinfer.demo.RuntimeLogBuffer
import android.provider.Settings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.mobiinfer.demo.ConversationStore
import com.mobiinfer.demo.MainActivity
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.CriticalLog
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.R
import com.mobiinfer.demo.agent.device.AgentAccessibilityService
import com.mobiinfer.demo.agent.device.AndroidDeviceActions
import com.mobiinfer.demo.agent.device.AndroidPersonalActions
import com.mobiinfer.demo.agent.device.AndroidSystemActions
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityGuard
import com.mobiinfer.demo.agent.device.Consent
import com.mobiinfer.demo.agent.device.ConsentStore
import com.mobiinfer.demo.agent.device.ControlBannerOverlay
import com.mobiinfer.demo.agent.device.DeviceTools
import com.mobiinfer.demo.agent.device.ElevatedTools
import com.mobiinfer.demo.agent.device.PersonalTools
import com.mobiinfer.demo.agent.device.ShellAllowlist
import com.mobiinfer.demo.agent.device.ShellState
import com.mobiinfer.demo.agent.device.ShizukuShell
import com.mobiinfer.demo.agent.device.ToolOffer
import com.mobiinfer.demo.agent.device.Workspace
import com.mobiinfer.demo.agent.decision.DecisionEngine
import com.mobiinfer.demo.agent.decision.ChatRecovery
import com.mobiinfer.demo.agent.decision.ReplyChoices
import com.mobiinfer.demo.agent.decision.DecisionGate
import com.mobiinfer.demo.agent.decision.DecisionLedger
import com.mobiinfer.demo.agent.decision.DecisionSettings
import com.mobiinfer.demo.agent.decision.DecisionStore
import com.mobiinfer.demo.agent.decision.DecisionTools
import com.mobiinfer.demo.agent.decision.DedicatedDecisionClassifier
import com.mobiinfer.demo.agent.decision.LocalClassifier
import com.mobiinfer.demo.agent.decision.OpenRouterClassifier
import com.mobiinfer.demo.agent.decision.RuntimeActions
import com.mobiinfer.demo.agent.memory.MemoryImport
import com.mobiinfer.demo.agent.memory.MemoryStore
import com.mobiinfer.demo.agent.memory.MemoryTools
import com.mobiinfer.demo.agent.device.AndroidContentActions
import com.mobiinfer.demo.agent.device.ContentTools
import com.mobiinfer.demo.agent.device.NotificationInbox
import com.mobiinfer.demo.agent.AgentArgError
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.device.AccessPrompter
import com.mobiinfer.demo.agent.online.ChatRoute
import com.mobiinfer.demo.agent.online.ModelRoute
import com.mobiinfer.demo.agent.online.OnlineChatSource
import com.mobiinfer.demo.agent.online.OnlineSettings
import com.mobiinfer.demo.agent.online.RoutedChatCompletionSource
import com.mobiinfer.demo.monitor.CallLog
import com.mobiinfer.demo.monitor.CallRecord
import com.mobiinfer.demo.monitor.DecodeMeter
import com.mobiinfer.demo.monitor.ModelKind
import com.mobiinfer.demo.monitor.NeuronProbe
import com.mobiinfer.demo.monitor.OnlineFacts
import com.mobiinfer.demo.agent.extend.AgentInstructions
import com.mobiinfer.demo.agent.extend.AgentPrompt
import com.mobiinfer.demo.agent.extend.AuditLog
import com.mobiinfer.demo.agent.extend.BuiltinSkills
import com.mobiinfer.demo.agent.extend.ExtensionGate
import com.mobiinfer.demo.agent.extend.ExtensionTools
import com.mobiinfer.demo.agent.extend.PluginDeviceBridge
import com.mobiinfer.demo.agent.extend.PluginHttp
import com.mobiinfer.demo.agent.extend.PluginManager
import com.mobiinfer.demo.agent.extend.PluginStore
import com.mobiinfer.demo.agent.extend.QuickJsEngines
import com.mobiinfer.demo.agent.extend.SkillStore
import com.mobiinfer.demo.agent.secrets.Secrets
import com.mobiinfer.demo.agent.ui.PanelTools
import com.mobiinfer.demo.agent.ui.PanelWriter
import com.mobiinfer.demo.agent.ui.StageComparison
import com.mobiinfer.demo.agent.ui.UiTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * The process-wide [AgentRuntime]: built once, and asking the engine and the
 * settings for their current values at every turn, so a changed setting or a
 * newly added API key applies to the next turn without a restart.
 */
object AgentRuntimeProvider {

    @Volatile
    private var runtime: AgentRuntime? = null

    @Volatile
    private var environment: AgentToolEnvironment? = null

    @Volatile
    private var gate: CapabilityGuard? = null

    fun get(context: Context): AgentRuntime = runtime ?: synchronized(this) {
        runtime ?: create(context.applicationContext).also { runtime = it }
    }

    /** The runtime if one was made already; never builds one. */
    fun peek(): AgentRuntime? = runtime

    /** The gate every device tool passes; made once. A screen or the bubble attaches itself while it is in front. */
    fun guard(context: Context): CapabilityGuard = gate ?: synchronized(this) {
        gate ?: run {
            val app = context.applicationContext
            CapabilityGuard(
                consent = ConsentStore(ModelPrefsStore.prefs(app)),
                systemGrants = { capability ->
                    capability.permissions.all {
                        ContextCompat.checkSelfPermission(app, it) == PackageManager.PERMISSION_GRANTED
                    }
                },
                basePrompter = null,
            )
        }.also { gate = it }
    }

    @Volatile
    private var plugins: PluginManager? = null

    @Volatile
    private var shell: ShizukuShell? = null

    @Volatile
    private var allowlist: ShellAllowlist? = null

    /** The shell Shizuku gives; the Permissions & access screen shows what state it is in. */
    internal fun shell(context: Context): ShizukuShell =
        shell ?: ShizukuShell(context.applicationContext).also { shell = it }

    /** The kinds of shell command the user allowed for good. */
    internal fun allowlist(context: Context): ShellAllowlist =
        allowlist ?: ShellAllowlist(ModelPrefsStore.prefs(context.applicationContext)).also { allowlist = it }

    /** The agent's own system prompt; the Permissions & access screen shows it and can put another back. */
    internal fun agentPrompt(context: Context): AgentPrompt =
        AgentPrompt(File(File(context.applicationContext.filesDir, "agent"), AgentPrompt.FILE_NAME))

    @Volatile
    private var chatHost: AgentChatHost? = null

    /** The assistant behind the bubble, and its thread; made once. */
    internal fun host(context: Context): AgentChatHost = chatHost ?: synchronized(this) {
        chatHost ?: createHost(context.applicationContext).also { chatHost = it }
    }

    /** The assistant's host if one was made already; never builds one. */
    internal fun peekHost(): AgentChatHost? = chatHost

    private fun createHost(app: Context): AgentChatHost = AgentChatHost(
        runtime = get(app),
        store = AgentChatHost.AppStore(app),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        threadId = { ModelPrefsStore.getAssistantThreadId(app) ?: AgentChatHost.DEFAULT_THREAD_ID },
        freshThread = { ConversationStore.newDraftId().also { ModelPrefsStore.setAssistantThreadId(app, it) } },
        // The agent runs on the loopback server's path, or online for a conversation switched to it.
        ready = {
            LlamaEngine.getInstanceOrNull()?.hasLoopbackServer == true ||
                routeOf(app, ModelPrefsStore.getAssistantThreadId(app) ?: AgentChatHost.DEFAULT_THREAD_ID) == ChatRoute.ONLINE
        },
        threadTitle = app.getString(R.string.assistant_thread_title),
        labels = AgentRunRenderer.Labels(
            stopped = { app.getString(R.string.agent_run_stopped) },
            failed = { reason -> app.getString(R.string.agent_run_failed, reason) },
            fellBack = { app.getString(R.string.online_fell_back) },
        ),
    )

    /** What the bubble asks of the chat screen: to show the assistant's thread, with text to send there. */
    internal class AssistantRequest(val text: String?)

    // The bubble's request for the chat screen. It is handed over inside the
    // process and never read from an Intent, so no other app can send text.
    private val assistantRequest = AtomicReference<AssistantRequest?>(null)

    /** The bubble's request, taken by the screen that acts on it; null when there is none. */
    internal fun takeAssistantRequest(): AssistantRequest? = assistantRequest.getAndSet(null)

    private fun bringUpChat(context: Context, request: AssistantRequest): Boolean {
        assistantRequest.set(request)
        return try {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            true
        } catch (e: Exception) {
            assistantRequest.compareAndSet(request, null)
            false
        }
    }

    /**
     * The bubble could not run [text] itself: no model is loaded on the path
     * the agent needs. The chat screen is brought up; it loads the model and
     * sends the text in the assistant's thread. Returns false, without keeping
     * the text, when the screen could not be brought up.
     */
    internal fun handOverToApp(context: Context, text: String): Boolean =
        bringUpChat(context, AssistantRequest(text))

    /**
     * Brings the chat screen up: on the assistant's thread where it has
     * anything to show, else on whatever the screen shows. False when the
     * screen could not be brought up.
     */
    internal fun openAssistantThread(context: Context): Boolean =
        bringUpChat(context, AssistantRequest(text = null))

    private fun personalTexts(app: Context) = PersonalTools.Texts(
        smsTitle = app.getString(R.string.sms_confirm_title),
        smsTo = app.getString(R.string.sms_to),
        smsText = app.getString(R.string.sms_message),
        smsNotConfirmed = app.getString(R.string.sms_not_confirmed),
        smsNotAllowed = app.getString(R.string.sms_not_allowed),
        photoTaken = app.getString(R.string.photo_taken),
        photoSaved = app.getString(R.string.photo_saved),
        photoCancelled = app.getString(R.string.photo_cancelled),
        spoken = app.getString(R.string.spoken),
        nothingHeard = app.getString(R.string.nothing_heard),
    )

    private fun environment(app: Context): AgentToolEnvironment =
        environment ?: synchronized(this) {
            environment
                ?: AgentToolEnvironment.create(braveApiKey = { ModelPrefsStore.getBraveApiKey(app) }).also { environment = it }
        }

    /**
     * Checks a Brave Search [key] with one small search: null when Brave
     * accepts it, else why not. The reason never contains the key.
     */
    suspend fun checkSearchKey(context: Context, key: String): String? {
        val candidate = key.trim()
        val brave = BraveSearch(environment(context.applicationContext).http) { candidate }
        return try {
            brave.search("Brave Search", count = 1)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message?.replace(candidate, "***")
        }
    }

    /** What the approval dialogs of self-extension say. */
    private fun extensionTexts(app: Context) = ExtensionTools.Texts(
        installPlugin = app.getString(R.string.plugin_install_title),
        changePlugin = app.getString(R.string.plugin_change_title),
        enablePlugin = app.getString(R.string.plugin_enable_title),
        saveSkill = app.getString(R.string.skill_save_title),
        deleteSkill = app.getString(R.string.skill_delete_title),
        writeInstructions = app.getString(R.string.instructions_write_title),
        writePrompt = app.getString(R.string.prompt_write_title),
        version = app.getString(R.string.extension_version),
        whatItDoes = app.getString(R.string.extension_what),
        capabilities = app.getString(R.string.extension_capabilities),
        source = app.getString(R.string.extension_source),
        replace = app.getString(R.string.instructions_replace),
        append = app.getString(R.string.instructions_append),
        secrets = app.getString(R.string.extension_secrets),
    )

    /** What the shell's confirmation says. */
    private fun elevatedTexts(app: Context) = ElevatedTools.Texts(
        shellTitle = app.getString(R.string.agent_shell_confirm_title),
        shellCommand = app.getString(R.string.agent_shell_command),
        shellAlways = app.getString(R.string.agent_shell_always),
        shellNotConfirmed = app.getString(R.string.agent_shell_not_confirmed),
    )

    /** What the approval dialogs of a rule say. */
    private fun decisionTexts(app: Context) = DecisionTools.Texts(
        save = app.getString(R.string.decision_save_title),
        change = app.getString(R.string.decision_change_title),
        delete = app.getString(R.string.decision_delete_title),
        what = app.getString(R.string.extension_what),
        listens = app.getString(R.string.decision_listens),
        onlyWhen = app.getString(R.string.decision_only_when),
        sends = app.getString(R.string.decision_sends),
        acts = app.getString(R.string.decision_acts),
        source = app.getString(R.string.extension_source),
    )

    /** True when a rule is judged by a model off the phone: its own choice, or the setting's when it makes none. */
    private fun offPhone(rule: DecisionStore.Rule, setting: String): Boolean = (rule.classifier ?: setting) == DecisionStore.OPENROUTER

    /**
     * Checks an OpenRouter [key]: null when it is accepted, else why not.
     * The reason never contains the key.
     */
    suspend fun checkDecisionKey(context: Context, key: String): String? =
        OpenRouterClassifier.check(environment(context.applicationContext).http, key)

    /**
     * Reads the agent's plugins again: the ones it wrote, changed or
     * switched since are on offer from its next turn.
     */
    suspend fun reloadPlugins(context: Context): PluginManager.Report {
        get(context.applicationContext)
        return checkNotNull(plugins) { "The runtime made no plugin manager" }.reload()
    }

    private fun create(app: Context): AgentRuntime {
        val env = environment(app)
        val prefs = ModelPrefsStore.prefs(app)
        // Every call to a model is noted, the phone's and the online one's, for the dashboard.
        val calls = callLog(app)
        val made = AtomicReference<AgentRuntime>()
        val trace = RuntimeTrace()
        lateinit var catalog: ToolCatalog
        val router = RoutedChatCompletionSource(
            local = { request -> LlamaEngine.getInstance(app).agentCompletionSource().stream(request) },
            online = OnlineChatSource(
                settings = { OnlineSettings.from(prefs) },
                key = { ModelPrefsStore.getOnlineApiKey(prefs) },
            ),
            agentSession = { made.get()?.currentSessionId },
            route = { conversationId -> routeOf(app, conversationId) },
            canFallBack = { LlamaEngine.getInstanceOrNull()?.hasLoopbackServer == true },
            settings = { OnlineSettings.from(prefs) },
            calls = calls,
            meter = onlineMeter(),
            onFallBack = { CriticalLog.log("online", "the online model could not answer; the turn is answered on the phone") },
        )
        online = OnlineAccess(router, calls)
        val llm = EngineAgentLlmClient(
            // The model name is a placeholder: the engine fills in the loaded
            // model, the sampling settings and the answer budget per turn.
            source = router,
            modelId = "agent",
        )
        // Everything the agent keeps for itself is under files/agent.
        val home = File(app.filesDir, "agent")
        // Roles, skills and the instructions are read from disk for every run,
        // so a file added meanwhile is on offer.
        val rolesDirectory = File(home, "agents")
        val workspace = Workspace(File(home, "workspace"))
        // What changed in each build, for the agent to read: a file in its workspace, each new build added on top.
        runCatching {
            val current = workspace.resolve("CHANGELOG.md").takeIf { it.isFile }?.readText()
            BuildNotes.missing(current).takeIf { it.isNotEmpty() }?.let { workspace.write("CHANGELOG.md", BuildNotes.merged(current, it)) }
        }
        // What the agent remembers between chats. The file of facts it kept before it had a memory is read in once and left where it is.
        val memory = memoryStore(app)
        runCatching {
            memory.importOnce { workspace.resolve("memory.json").takeIf { it.isFile }?.readText()?.let(MemoryImport::fromWorkspaceJson).orEmpty() }
        }
        val gate = guard(app)
        val audit = AuditLog(File(home, "audit.jsonl"))
        // The agent's further reach: the system's settings and log, the screen, and a shell
        // through Shizuku when the phone has it. All of it behind the same gate.
        allowlist = ShellAllowlist(ModelPrefsStore.prefs(app))
        val phone = ShizukuShell(app).also { shell = it }
        val elevated = ElevatedTools(
            system = AndroidSystemActions(app),
            screen = { AgentAccessibilityService.screen() },
            shell = phone,
            guard = gate,
            allowlist = checkNotNull(allowlist),
            banner = ControlBannerOverlay(app),
            texts = elevatedTexts(app),
            appLog = { RuntimeLogBuffer.snapshotLines() },
        )
        // What the phone kept for the user, read on request: a group of its own, since it is their correspondence.
        val content = ContentTools(AndroidContentActions(app), gate)
        // The online model as a writer of pages: an agent on the phone can say what a panel should show, and have the page written.
        // These calls are not in the dashboard's list of calls, which notes the conversation's own.
        val pages = PanelWriter(
            EngineAgentLlmClient(
                source = OnlineChatSource(settings = { OnlineSettings.from(prefs) }, key = { ModelPrefsStore.getOnlineApiKey(prefs) }),
                modelId = "panel",
            ),
        )
        val panelWriter = UiTool.Writer { title, spec ->
            if (ModelPrefsStore.getOnlineApiKey(prefs).isNullOrBlank()) {
                throw AgentArgError("A spec needs the online model, and no key is saved for it in Settings: write the page yourself in html")
            }
            // What a spec says leaves the phone, so exactly that is shown first and sent on a yes. The answer kept for good is
            // the online model's capability, since it is the same model and the same key as a conversation that goes online.
            when (gate.decision(Capability.ONLINE_MODEL)) {
                Consent.ALLOW -> Unit
                Consent.DENY -> throw AgentArgError("The user has said never to use the online model: write the page yourself in html")
                Consent.ASK -> when (gate.confirmAllowing("Let the online model write this panel?", listOf("What is sent" to spec.take(300)), "Always allow the online model")) {
                    AccessPrompter.Always.YES -> Unit
                    AccessPrompter.Always.ALWAYS -> ConsentStore(prefs).set(Capability.ONLINE_MODEL, Consent.ALLOW)
                    AccessPrompter.Always.NO, null -> throw AgentArgError("The user did not let the online model write this page: write it yourself in html")
                }
            }
            pages.write(title, spec)
        }
        // The agent's own prompt, which it may rewrite; read for every run, the subagents' too.
        val prompt = AgentPrompt(File(home, AgentPrompt.FILE_NAME))
        // What the agent is told about itself, read whenever a prompt is built.
        val self = SelfFacts(app, prefs) { router.routeNow().asWhere() }
        // The question the agent has open right now; text typed meanwhile answers it.
        val questions = OpenQuestions()

        /** What `model_status` says: the engine's readings, with the phone and the last call. */
        suspend fun modelStatus(): Map<String, Any?> {
            val phone = self.facts().phone
            // Asked for during a run, so the engine is there; when it is not, that is the answer.
            val engine = LlamaEngine.getInstanceOrNull() ?: return mapOf("phone" to phone)
            // The route is the running conversation's: asked of no conversation, it is always the phone's.
            val conversation = made.get()?.currentSessionId
            val telemetry = EngineTelemetry(app, engine).also { reading ->
                reading.online = { onlineFacts(app, conversation) }
                reading.calls = { recentCalls(app, 10) }
            }
            return ControlJson.reading(telemetry.read()) + mapOf(
                "phone" to phone,
                "app" to self.installed(),
                "lastCall" to recentCalls(app, 1).firstOrNull()?.let { ControlJson.call(it) },
            )
        }

        /**
         * What a panel that asked for the feed is given: the engine's readings
         * and whether a run is going. State and figures only: no words of any
         * conversation, and nothing a key was ever part of.
         */
        suspend fun panelFeed(): String = AgentJson.write(mapOf(
            "engine" to modelStatus(), "running" to (made.get()?.isRunning == true),
            "inspector" to mapOf("lifecycle" to trace.lifecycle(), "timeline" to AppTimeline.read(8)["events"]),
        ))

        /** `set_model_route`: as the Online chip does it, for the conversation that is running. */
        suspend fun switchRoute(to: SelfKnowledge.Where): String {
            val now = router.routeNow().asWhere()
            if (now == to) return "This conversation already answers with ${to.named()}; nothing changed."
            val conversation = made.get()?.currentSessionId
                ?: return "No conversation is running, so there is nothing to switch."
            return when (switchOnlineModel(app, conversation)) {
                OnlineSwitch.TURNED_ON -> "Done: from the next turn on, the online model answers this conversation."
                OnlineSwitch.TURNED_OFF -> "Done: from the next turn on, the phone's own model answers this conversation."
                OnlineSwitch.NO_KEY -> "No online model is set up. The user has to save a key in the app's Settings first."
                OnlineSwitch.DENIED -> "The user has said never to send this conversation to an online model."
                OnlineSwitch.NOT_CHANGED -> "The user was asked and did not agree, so nothing changed."
            }
        }

        /** `request_access`: opens what stands in the way, once the user has said yes. */
        suspend fun openAccess(kind: AccessKind): String = withContext(Dispatchers.Main) {
            try {
                when (kind) {
                    AccessKind.SHIZUKU ->
                        if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
                            // The Permissions & access screen raises Shizuku's question as it opens, and watches for the answer.
                            app.startActivity(
                                Intent(app, AgentAccessActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    .putExtra(AgentAccessActivity.EXTRA_ASK_SHIZUKU, true),
                            )
                            "The app's Permissions & access screen was opened and Shizuku's question raised on it. " +
                                "The user has to tap Allow there; try the tool again once they have."
                        } else {
                            val intent = app.packageManager.getLaunchIntentForPackage(ShizukuShell.SHIZUKU_PACKAGE)
                                ?: throw IllegalStateException("Shizuku is not installed")
                            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            "Shizuku is not running, so the Shizuku app was opened. It has to be started there first; it needs wireless debugging."
                        }

                    AccessKind.ACCESSIBILITY -> {
                        app.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        "The phone's Accessibility settings were opened, for the service \"Rosa Agent control\"."
                    }

                    AccessKind.NOTIFICATIONS -> {
                        NotificationInbox.openSettings(app)
                        "The phone's Notification access settings were opened. The user has to allow \"Rosa Agent notifications\" there; try the tool again once they have."
                    }

                    else -> {
                        app.startActivity(Intent(app, AgentAccessActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        "The app's Permissions & access screen was opened."
                    }
                }
            } catch (e: Exception) {
                "Nothing could be opened: ${e.javaClass.simpleName}: ${e.message?.take(160) ?: ""}".trim()
            }
        }

        val status = StatusTools(
            status = { modelStatus() },
            route = { router.routeNow().asWhere() },
            setRoute = { switchRoute(it) },
            openAccess = { openAccess(it) },
            confirm = { title, lines -> gate.confirm(title, lines) },
        )
        val inspector = RuntimeInspector(app, trace, { catalog }) { title, lines -> gate.confirm(title, lines) }
        val neurons = NeuronTools(
            checkLab = inspector::checkLab,
            model = { LlamaEngine.loadedModelId },
            session = NeuronProbe::session,
            run = { id, prompt, edits ->
                val engine = LlamaEngine.getInstanceOrNull() ?: error("unavailable")
                engine.runNeuronLab(id, prompt, edits)
            },
            runJson = { id, op, payload ->
                val engine = LlamaEngine.getInstanceOrNull() ?: error("unavailable")
                engine.runNeuronLabJson(id, op, payload)
            },
        )
        val baseTools = {
            // Subagents only look things up: they never act on the phone themselves.
            val lookup = DefaultTools.withSubagents(env, llm, { AgentRoles.load(rolesDirectory) }, prompt = { prompt.read() })
            lookup + DeviceTools(AndroidDeviceActions(app), gate, workspace, questions).all +
                PersonalTools(AndroidPersonalActions(app), gate, personalTexts(app)).all + elevated.all +
                UiTool.create(panelWriter) + PanelTools.all() + status.all + MemoryTools(memory).all
        }
        // The secrets a plugin may send in request headers, and the way a request is made for one. A value is
        // read at the moment of the request, and goes into it and nowhere else.
        val secrets = Secrets.store(app)
        val pluginHttp = PluginHttp(env.http) { name ->
            secrets.get(name)
                ?: throw IllegalStateException(
                    // Saved but unreadable, as after a return to factory settings, is another matter from never saved.
                    if (name in secrets.names()) {
                        "The secret \"$name\" is saved but cannot be read back with this phone's key; the user has to enter it again in Settings, under Secrets for plugins."
                    } else {
                        "There is no secret named \"$name\" saved in the app. The user has to save it in Settings, under Secrets for plugins, first."
                    },
                )
        }
        val pluginStore = PluginStore(File(home, "plugins"))
        val manager = PluginManager(
            store = pluginStore,
            engines = QuickJsEngines(),
            bridge = { manifest ->
                PluginDeviceBridge(
                    manifest,
                    baseTools,
                    gate,
                    // What a script prints is for the log only; a line is kept short.
                    { text ->
                        Log.i(PLUGIN_LOG, text.take(400))
                        // The app's own log too, since the agent can read that: how it sees what its plugins print.
                        CriticalLog.log("plugin", text.take(400))
                    },
                    root = app,
                    http = { request ->
                        val (reply, sent) = pluginHttp.request(request)
                        // What was asked and what came back, with the names of the secrets used and never their values.
                        audit.record(
                            "plugin_http",
                            System.currentTimeMillis(),
                            mapOf("plugin" to manifest.name, "method" to sent.method, "host" to sent.host, "status" to reply.status, "secrets" to sent.secretNames),
                        )
                        mapOf("status" to reply.status, "headers" to reply.headers, "body" to reply.body, "truncated" to reply.truncated)
                    },
                )
            },
            reserved = { baseTools().map { it.name }.toSet() + ToolGroups.NEURONS.tools + ToolGroups.INTROSPECTION.tools + LoadToolsTool.NAME },
            audit = audit,
        )
        plugins = manager
        val skillStore = SkillStore(File(home, "skills"))
        val instructions = AgentInstructions(File(home, "AGENTS.md"))
        val extension = ExtensionTools(
            skills = skillStore,
            plugins = manager,
            store = pluginStore,
            instructions = instructions,
            prompt = prompt,
            gate = ExtensionGate(gate),
            audit = audit,
            texts = extensionTexts(app),
            secretNames = { secrets.names() },
        )
        // A tool whose way in is not there is left out, so the model's small context is not spent on it,
        // and so is a group the agent has not asked for with load_tools in this conversation.
        val offer = ToolOffer(
            controlService = { AgentAccessibilityService.screen() != null },
            shellInstalled = { phone.installed() },
            shellReady = { phone.state() == ShellState.READY },
            granted = { permission -> ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED },
        )
        val loadedTools = LoadedTools()
        val loadTools = LoadToolsTool({ catalog }, loadedTools)
        // The rules that act on what the agent does. A verdict and an action of theirs go to an audit of their own,
        // so the record of what the agent changed in itself is not crowded out by them.
        val rules = decisionStore(app)
        val ruleLedger = decisionLedger(app)
        val ruleAudit = decisionAudit(app)
        val ruleTools = DecisionTools(
            store = rules,
            ledger = ruleLedger,
            // Of the conversation making the call: one chat's model is not shown another's.
            recent = { limit -> made.get()?.let { it.recentEvents(limit, it.currentSessionId) }.orEmpty() },
            engine = { decisions(app) },
            gate = DecisionGate(gate),
            audit = ruleAudit,
            texts = decisionTexts(app),
            sends = { rule -> whereJudged(app, rule) },
        )
        val experiments = ControlledExperiments(
            owner = { made.get()?.currentSessionId },
            tools = { catalog.current() },
            trace = trace,
            confirm = { title, lines -> gate.confirm(title, lines) },
            target = { chat ->
                // Never use the fallback router for probes. Recheck permission and the
                // selected route for every sample, including after the user confirms.
                val route = routeOf(app, chat)
                val name = if (route == ChatRoute.ONLINE) "online" else "phone"
                fun sameRoute() = made.get()?.isRunning == true && routeOf(app, chat) == route &&
                    trace.executing(chat) == name
                if (!sameRoute()) throw AgentArgError("Run this in an active chat without fallback")
                if (route == ChatRoute.ONLINE) {
                    val config = OnlineSettings.from(prefs)
                    val key = ModelPrefsStore.getOnlineApiKey(prefs)
                    if (key.isNullOrBlank()) throw AgentArgError("Online model not configured")
                    ControlledExperiments.Target(name, config.model, OnlineChatSource(
                        settings = { config.copy(thinking = com.mobiinfer.demo.agent.online.Thinking.OFF) },
                        key = { key },
                    )) {
                        sameRoute() && config == OnlineSettings.from(prefs) && key == ModelPrefsStore.getOnlineApiKey(prefs)
                    }
                } else {
                    val engine = LlamaEngine.getInstanceOrNull() ?: throw AgentArgError("Local engine unavailable")
                    val model = LlamaEngine.loadedModelId ?: throw AgentArgError("Load a local model first")
                    ControlledExperiments.Target(name, model, ChatCompletionSource { engine.agentCompletion(it) }) {
                        sameRoute() && engine === LlamaEngine.getInstanceOrNull() && model == LlamaEngine.loadedModelId &&
                            engine.hasLoopbackServer && engine.isReady
                    }
                }
            },
        )
        catalog = ToolCatalog(
            all = { baseTools() + extension.all + manager.tools() + ruleTools.all + content.all + neurons.all + inspector.tools + experiments.tool + loadTools.create() },
            canRun = offer::offered,
            loaded = loadedTools,
        ).apply { sessionId = { made.get()?.currentSessionId } }
        this.catalog = catalog
        groups = loadedTools
        // What the model was last given, by name and by plugin generation; anything else is a change mid-run.
        fun signature(tools: List<AgentTool>): String = tools.joinToString(",") { it.name } + "@" + manager.generation

        /** Which secrets there are, said only while this conversation may be writing a plugin: a manifest names them. */
        fun secretsNote(): String? {
            if (!loadedTools.isLoaded(made.get()?.currentSessionId, ToolGroups.PLUGINS.key)) return null
            val names = secrets.names()
            if (names.isEmpty()) return null
            return "Secrets are saved in the app's Settings, which a plugin may send in request headers when its manifest names them: " +
                names.joinToString(", ") + ". You and the plugin never see their values; a plugin refers to one as \${secret:name}."
        }
        val served = AtomicReference("")
        // The route the prompt last described; a change mid-run is built into the next turn.
        val servedRoute = AtomicReference("")
        // The memory as the prompt last carried it; one saved or forgotten since is built into the next turn too.
        val servedMemory = AtomicReference<List<String>>(emptyList())
        val memoryLines = { memory.block(MemoryStore.BLOCK_CHARS) }
        val tools = { catalog.current().also { served.set(signature(it)) } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { manager.ensureLoaded() }
        scope.launch {
            LlamaEngine.instances.collectLatest { engine ->
                if (engine == null) trace.changed("none")
                else engine.state.collect { state -> trace.changed(ControlJson.state(state)["name"].toString()) }
            }
        }
        val runtime = AgentRuntime(
            inspector = trace,
            llm = llm,
            scope = scope,
            tools = tools,
            toolsChanged = { signature(catalog.current()) != served.get() },
            promptChanged = { router.routeNow().name != servedRoute.get() || memoryLines() != servedMemory.get() },
            questions = questions,
            panelFeed = { panelFeed() },
            systemPrompt = {
                servedRoute.set(router.routeNow().name)
                servedMemory.set(memoryLines())
                SystemPromptBuilder.build(
                    SystemPromptBuilder.Options(
                        tools = tools(),
                        now = env.now(),
                        timeZone = env.timeZone(),
                        // The agent's own prompt, or the built-in one until it writes another.
                        prompt = prompt.read(),
                        // One line saying what is not there beats tools that can only refuse.
                        // What the agent is: it guessed at that for an evening, and said a Fold 7 for this phone.
                        notes = listOfNotNull(offer.locked()) + SelfKnowledge.lines(self.facts()) + listOfNotNull(secretsNote()),
                        instructions = listOfNotNull(instructions.read()),
                        skills = BuiltinSkills.all + skillStore.list(),
                        // A screenful of what is remembered; the rest is found with recall.
                        memory = servedMemory.get(),
                    ).also { trace.assembled(it.memory.size, it.skills.size, it.instructions.size) }
                )
            },
            // Asked per run, so a model changed or reloaded in between is followed;
            // a conversation that goes online has the online model's window.
            contextWindow = {
                if (router.routeNow() == ChatRoute.ONLINE) OnlineSettings.from(prefs).contextWindow
                else LlamaEngine.getInstance(app).getLoadedContextSize() ?: LlamaEngine.getContextSize(app)
            },
        ).also { made.set(it) }

        // What judges the rules: a model on OpenRouter, a dedicated Tier 1 resident
        // local Decision model (running concurrently on CPU KleidiAI without touching
        // HTP), or the primary loopback model once a run has ended.
        val engine = LlamaEngine.getInstance(app)
        val orchestrator = orchestrator(app)
        val offPhone: (DecisionStore.Rule) -> Boolean = { rule -> offPhone(rule, DecisionSettings.from(prefs).classifier) }
        val openrouter = OpenRouterClassifier(env.http, { DecisionSettings.from(prefs) }) { ModelPrefsStore.getOpenRouterApiKey(prefs) }
        val sharedLocal = LocalClassifier(
            source = { engine.takeIf { it.hasLoopbackServer }?.agentCompletionSource() },
            busy = { runtime.isRunning || engine.decodeMeter.reading().active },
        )
        val dedicatedLocal = DedicatedDecisionClassifier(
            ensureResident = { ensureDecisionModelResident(app, orchestrator) },
            runResident = { sys, usr, maxTok ->
                orchestrator.runResidentCompletion(
                    role = com.mobiinfer.demo.ModelRole.DECISION,
                    systemPrompt = sys,
                    userPrompt = usr,
                    maxTokens = maxTok,
                    temperature = 0f,
                    enableThinking = false,
                )
            },
            fallback = sharedLocal,
        )
        runtime.replyChoices = ReplyChoices(
            scope = scope,
            local = dedicatedLocal,
            enabled = { prefs.getBoolean(ReplyChoices.KEY, false) && gate.decision(Capability.DECISIONS) != Consent.DENY },
        )
        runtime.recovery = ChatRecovery(
            scope = scope,
            local = dedicatedLocal,
            enabled = { prefs.getBoolean(ChatRecovery.KEY, false) && gate.decision(Capability.DECISIONS) != Consent.DENY },
            concurrent = { orchestrator.canRunConcurrentlyWithPrimary(com.mobiinfer.demo.ModelRole.DECISION) },
        )
        decisions = DecisionEngine(
            events = runtime.events,
            rules = rules::list,
            classifier = { rule -> if (offPhone(rule)) openrouter else dedicatedLocal },
            remote = offPhone,
            canRunConcurrently = { rule ->
                offPhone(rule) || orchestrator.canRunConcurrentlyWithPrimary(com.mobiinfer.demo.ModelRole.DECISION)
            },
            // Sending what happened off the phone is a capability like any other: asked until allowed for good.
            leave = { gate.admit(Capability.DECISIONS) },
            allowed = { gate.decision(Capability.DECISIONS) != Consent.DENY },
            actions = RuntimeActions(runtime, { host(app) }) { text -> CriticalLog.log("decision", text.take(400)) },
            ledger = ruleLedger,
            audit = ruleAudit,
            scope = scope,
        ).also { it.start() }
        return runtime
    }

    /** The rules as files, under files/agent/decisions; made once, without building the runtime. */
    internal fun decisionStore(context: Context): DecisionStore =
        decisionStore ?: DecisionStore(File(File(context.applicationContext.filesDir, "agent"), DECISIONS_DIRECTORY)).also { decisionStore = it }

    /** What the agent remembers between chats, under files/agent/memory; made once, without building the runtime. */
    @Synchronized
    internal fun memoryStore(context: Context): MemoryStore =
        memoryStore ?: MemoryStore(File(File(context.applicationContext.filesDir, "agent"), MEMORY_DIRECTORY)).also { memoryStore = it }

    /** Which rules are on and what they did; made once, without building the runtime. */
    internal fun decisionLedger(context: Context): DecisionLedger =
        decisionLedger ?: DecisionLedger(ModelPrefsStore.prefs(context.applicationContext)).also { decisionLedger = it }

    /** The engine that acts on the rules; builds the runtime if there is none yet. */
    internal fun decisions(context: Context): DecisionEngine {
        get(context.applicationContext)
        return checkNotNull(decisions) { "The runtime made no decision engine" }
    }

    /** The engine if the runtime was built already; never builds one. */
    internal fun decisionsIfMade(): DecisionEngine? = decisions

    /** Switches a rule on or off, as the Permissions & access screen does; the rules' own audit says which. */
    internal fun setRuleEnabled(context: Context, name: String, on: Boolean) {
        val ledger = decisionLedger(context.applicationContext)
        if (ledger.isEnabled(name) == on) return
        ledger.setEnabled(name, on)
        decisionAudit(context).record(if (on) "decision_on" else "decision_off", System.currentTimeMillis(), mapOf("rule" to name))
    }

    /** The record of every verdict and action of the rules; made once, without building the runtime. */
    internal fun decisionAudit(context: Context): AuditLog =
        ruleAudit ?: AuditLog(File(File(context.applicationContext.filesDir, "agent"), DECISION_AUDIT_FILE)).also { ruleAudit = it }

    /**
     * Where a rule is judged, for the user who is allowing it: a model on
     * OpenRouter by name, or the phone's own.
     */
    internal fun whereJudged(context: Context, rule: DecisionStore.Rule): String {
        val app = context.applicationContext
        val settings = DecisionSettings.from(ModelPrefsStore.prefs(app))
        return app.getString(if (offPhone(rule, settings.classifier)) R.string.decision_sends_online else R.string.decision_sends_local, settings.model)
    }

    @Volatile
    private var orchestratorInstance: com.mobiinfer.demo.ModelOrchestrator? = null

    /** Process-wide Option D [com.mobiinfer.demo.ModelOrchestrator] coordinating resident & swap tiers. */
    fun orchestrator(context: Context): com.mobiinfer.demo.ModelOrchestrator =
        orchestratorInstance ?: synchronized(this) {
            orchestratorInstance ?: run {
                val app = context.applicationContext
                val engine = LlamaEngine.getInstance(app)
                com.mobiinfer.demo.ModelOrchestrator(
                    driver = engine.createOrchestratorDriver(),
                    deviceProfile = {
                        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                        val info = android.app.ActivityManager.MemoryInfo()
                        am.getMemoryInfo(info)
                        val ramGb = ((info.totalMem + 500_000_000L) / 1_000_000_000L).toInt().coerceAtLeast(4)
                        com.mobiinfer.demo.DeviceTierProfile(
                            backend = LlamaEngine.getActiveBackend(),
                            totalRamGb = ramGb,
                            lowVmem = LlamaEngine.isLowVmemDevice(),
                        )
                    },
                )
            }.also { orchestratorInstance = it }
        }

    /** Stage requests never change the chat route or give the model tools. */
    internal fun stageComparison(context: Context): StageComparison {
        val app = context.applicationContext
        val prefs = ModelPrefsStore.prefs(app)
        val gate = guard(app)
        return StageComparison(
            enabled = { prefs.getBoolean(it.key, false) },
            admitOnline = {
                !ModelPrefsStore.getOnlineApiKey(prefs).isNullOrBlank() && gate.admit(Capability.ONLINE_MODEL)
            },
            online = { text ->
                val source = OnlineChatSource(
                    settings = { OnlineSettings.from(prefs).copy(thinking = com.mobiinfer.demo.agent.online.Thinking.OFF) },
                    key = { ModelPrefsStore.getOnlineApiKey(prefs) },
                )
                StageComparison.complete(source, text)
            },
            local = { text ->
                val engine = LlamaEngine.getInstance(app)
                val orch = orchestrator(app)
                if (ensureDecisionModelResident(app, orch)) {
                    orch.runResidentCompletion(
                        com.mobiinfer.demo.ModelRole.DECISION, StageComparison.SYSTEM, text, StageComparison.TOKENS,
                    ).takeIf { it.ok && it.finishReason != "length" }?.text
                } else if (engine.hasLoopbackServer && peek()?.isRunning != true && !engine.decodeMeter.reading().active) {
                    StageComparison.complete(engine.agentCompletionSource(), text)
                } else null
            },
        )
    }

    internal fun installedDecisionModel(app: Context): com.mobiinfer.demo.ModelInfo? {
        if (!ModelPrefsStore.isDecisionResidentEnabled(app)) return null
        return ModelPrefsStore.getSelectedModelForRole(
            context = app,
            role = com.mobiinfer.demo.ModelRole.DECISION,
            activeBackend = LlamaEngine.getActiveBackend(),
        )?.takeIf { LlamaEngine.modelsExist(app, it) }
    }

    private suspend fun ensureDecisionModelResident(
        app: Context,
        orchestrator: com.mobiinfer.demo.ModelOrchestrator,
    ): Boolean {
        val model = installedDecisionModel(app) ?: return false
        // A cold load can cost over a gigabyte. Leave Android's low-memory
        // reserve intact and let the classifier fall back to the shared model.
        if (orchestrator.residentSlot(com.mobiinfer.demo.ModelRole.DECISION)?.model?.id != model.id) {
            val am = app.getSystemService(android.app.ActivityManager::class.java) ?: return false
            val memory = android.app.ActivityManager.MemoryInfo().also(am::getMemoryInfo)
            val bytes = com.mobiinfer.demo.ModelCatalog.estimatedFootprintMb(model) * 1_000_000L
            if (memory.lowMemory || memory.availMem - memory.threshold < bytes) return false
        }
        val path = LlamaEngine.modelPath(app, model)
        return orchestrator.ensureResident(
            role = com.mobiinfer.demo.ModelRole.DECISION,
            model = model,
            modelPath = path,
        ) != null
    }

    @Volatile
    private var memoryStore: MemoryStore? = null
    private var decisionStore: DecisionStore? = null

    @Volatile
    private var decisionLedger: DecisionLedger? = null

    @Volatile
    private var ruleAudit: AuditLog? = null

    @Volatile
    private var decisions: DecisionEngine? = null

    /** What the screens need of the online model: the router, and the calls both models took. */
    internal class OnlineAccess(val source: RoutedChatCompletionSource, val calls: CallLog)

    @Volatile
    private var online: OnlineAccess? = null

    internal fun online(context: Context): OnlineAccess {
        get(context.applicationContext)
        return checkNotNull(online) { "The runtime made no router" }
    }

    @Volatile
    private var log: CallLog? = null

    /**
     * The log of every call to a model, the phone's and the online one's. Made
     * once, wherever it is asked for first, and given to the engine so it notes
     * its own calls there.
     */
    @Synchronized
    internal fun callLog(context: Context): CallLog {
        log?.let { return it }
        val made = CallLog(File(context.applicationContext.filesDir, CallLog.FILE_NAME)).also { LlamaEngine.callLog = it }
        log = made
        return made
    }

    /** The last calls to either model, the newest first. */
    fun recentCalls(context: Context, limit: Int): List<CallRecord> = callLog(context).recent(limit)

    @Volatile
    private var meter: DecodeMeter? = null

    /** The meter of the online model's stream; the same one for the router and the dashboard. */
    @Synchronized
    private fun onlineMeter(): DecodeMeter = meter ?: DecodeMeter().also { meter = it }

    /**
     * The route a conversation takes now: what it was switched to, unless the
     * user switched the online model off for good. Read for every call, every
     * turn and every reading of the dashboard.
     */
    fun routeOf(context: Context, conversationId: String?): ChatRoute {
        val app = context.applicationContext
        if (guard(app).decision(Capability.ONLINE_MODEL) == Consent.DENY) return ChatRoute.ON_DEVICE
        return ModelRoute.of(ModelPrefsStore.prefs(app), conversationId)
    }

    /** What switching a conversation's model came to. */
    enum class OnlineSwitch { TURNED_ON, TURNED_OFF, NO_KEY, DENIED, NOT_CHANGED }

    /**
     * Switches a conversation between the phone and the online model, as the
     * Online chip and /online do. Turning it on sends the conversation off
     * the phone, so that asks the user's leave every time, unless it was
     * allowed for good; with no key saved there is nowhere to send it. The
     * change applies from the next turn.
     */
    suspend fun switchOnlineModel(context: Context, conversationId: String): OnlineSwitch {
        val app = context.applicationContext
        if (routeOf(app, conversationId) == ChatRoute.ONLINE) {
            ModelRoute.set(app, conversationId, ChatRoute.ON_DEVICE)
            return OnlineSwitch.TURNED_OFF
        }
        if (ModelPrefsStore.getOnlineApiKey(app) == null) return OnlineSwitch.NO_KEY
        val gate = guard(app)
        if (gate.decision(Capability.ONLINE_MODEL) == Consent.DENY) return OnlineSwitch.DENIED
        // The dialog was closed without an answer: the conversation stays where it was.
        if (!gate.admit(Capability.ONLINE_MODEL)) return OnlineSwitch.NOT_CHANGED
        ModelRoute.set(app, conversationId, ChatRoute.ONLINE)
        return OnlineSwitch.TURNED_ON
    }

    /**
     * What the dashboard shows of the online model for the conversation on
     * screen: null until a key is saved for it, since then there is nothing to
     * set up. Read on a dashboard reading, off the main thread.
     */
    fun onlineFacts(context: Context, conversationId: String?): OnlineFacts? {
        val app = context.applicationContext
        if (ModelPrefsStore.getOnlineApiKey(app) == null) return null
        return OnlineFacts(
            settings = OnlineSettings.from(ModelPrefsStore.prefs(app)),
            route = routeOf(app, conversationId),
            decode = onlineMeter().reading(),
            last = callLog(app).latest.value?.takeIf { it.model.kind == ModelKind.ONLINE },
        )
    }

    @Volatile
    private var catalog: ToolCatalog? = null

    @Volatile
    private var groups: LoadedTools? = null

    /** Which tool groups are on offer where; the `/tools` list says so for the conversation shown. */
    internal fun toolGroups(context: Context, sessionId: String?): List<Pair<ToolGroups.Group, Boolean>> {
        get(context.applicationContext)
        val offered = checkNotNull(groups) { "The runtime made no tool catalog" }
        return ToolGroups.ALL.map { it to offered.isLoaded(sessionId, it.key) }
    }

    /** The same without making the runtime: empty while there is none, as a read from the control endpoint needs. */
    internal fun toolGroupsIfMade(sessionId: String?): List<Pair<ToolGroups.Group, Boolean>> {
        val offered = groups ?: return emptyList()
        return ToolGroups.ALL.map { it to offered.isLoaded(sessionId, it.key) }
    }

    /** Loads a group for a conversation as the agent's `load_tools` does, from outside a run; false when there is no runtime or no such group. */
    internal fun loadToolGroupIfMade(sessionId: String?, key: String): Boolean {
        val offered = groups ?: return false
        val group = ToolGroups.byKey(key) ?: return false
        if (sessionId == null) return false
        return offered.load(sessionId, group.key)
    }

    private const val PLUGIN_LOG = "MobiInferPlugin"
    private const val MEMORY_DIRECTORY = "memory"
    private const val DECISIONS_DIRECTORY = "decisions"
    private const val DECISION_AUDIT_FILE = "decision-audit.jsonl"
}
