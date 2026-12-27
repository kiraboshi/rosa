package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.CriticalLog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.content.res.use
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.R
import com.mobiinfer.demo.agent.AgentRuntimeProvider
import com.mobiinfer.demo.agent.decision.DecisionEngine
import com.mobiinfer.demo.agent.decision.ChatRecovery
import com.mobiinfer.demo.agent.decision.ReplyChoices
import com.mobiinfer.demo.agent.decision.DecisionLedger
import com.mobiinfer.demo.agent.decision.DecisionStore
import com.mobiinfer.demo.agent.decision.Verdict
import com.mobiinfer.demo.control.ControlController
import com.mobiinfer.demo.control.WindowTracking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.text.DateFormat
import java.util.Date

/**
 * "Permissions & access": what the agent may use on this phone, in one
 * place. Every answer the user gave can be seen and changed here; what
 * Android itself still has to grant is shown with the way to grant it,
 * including the two that only adb can. The rules the agent wrote are here
 * too, each with its switch.
 *
 * The screen is built in code rather than XML: it is one list of much the
 * same row, over the capabilities there are.
 */
class AgentAccessActivity : AppCompatActivity() {

    private lateinit var consent: ConsentStore
    private lateinit var allowlist: ShellAllowlist
    private lateinit var content: LinearLayout

    /** What was typed to try a rule on, and the last verdict shown; kept across the redraws a verdict causes. */
    private var trialText: String = ""
    private var lastTrial: Pair<String, String>? = null

    /** The rules' last change this screen drew. */
    private var drawn: Long = -1L

    /** A change came while the user was typing in a box to try a rule on; drawn once they leave it. */
    private var pendingRedraw = false

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }

    private val shizukuResult = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        // Written to the app's log: an evening of attempts left no trace of what Shizuku had answered.
        CriticalLog.log(
            "shizuku",
            "Shizuku answered the app's request: " + if (grantResult == PackageManager.PERMISSION_GRANTED) "allowed" else "not allowed",
        )
        if (requestCode == REQUEST_SHIZUKU) refresh()
    }

    // While the control endpoint is on, the inflater this screen hands out
    // notes its dialogs, so the endpoint can list and tap them (WindowTracking).
    override fun getSystemService(name: String): Any? {
        val given = super.getSystemService(name)
        return if (Context.LAYOUT_INFLATER_SERVICE == name && ControlController.isRunning) {
            // While the control endpoint is on, the inflater this screen hands out notes the dialogs made for it.
            WindowTracking.inflateThrough(this, given as? LayoutInflater)
        } else {
            given
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consent = ConsentStore(ModelPrefsStore.prefs(this))
        allowlist = AgentRuntimeProvider.allowlist(this)
        Shizuku.addRequestPermissionResultListener(shizukuResult)
        // Opened by the agent's request_access: Shizuku's question is raised here, where its answer is watched for.
        if (intent?.getBooleanExtra(EXTRA_ASK_SHIZUKU, false) == true) {
            intent?.removeExtra(EXTRA_ASK_SHIZUKU)
            allowShizuku()
        }
        setContentView(build())
        refresh()
        // A rule that acted, or a verdict made, while this screen is in front: its lines are drawn again.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val engine = AgentRuntimeProvider.decisionsIfMade()
                    // There is none until the agent's runtime is first made; a try makes it.
                    if (engine == null) {
                        delay(1_000)
                    } else {
                        engine.lastChange.first { it != drawn }
                        // Not while the user is typing a text to try: the box would be taken from under them.
                        if (currentFocus is TextInputEditText) pendingRedraw = true else refresh()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuResult)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Switched on in the phone's own settings meanwhile, or granted elsewhere.
        refresh()
    }

    // ---- the screen -------------------------------------------------------------

    private fun build(): View {
        val toolbar = Toolbar(this).apply {
            setTitle(R.string.agent_access_title)
            setTitleTextColor(ContextCompat.getColor(this@AgentAccessActivity, R.color.settings_text_primary))
            setBackgroundColor(ContextCompat.getColor(this@AgentAccessActivity, R.color.settings_canvas))
            navigationIcon = obtainStyledAttributes(intArrayOf(androidx.appcompat.R.attr.homeAsUpIndicator)).use { it.getDrawable(0) }
            setNavigationOnClickListener { finish() }
        }
        content = column()
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return column().apply {
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, actionBarHeight()))
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private fun actionBarHeight(): Int =
        obtainStyledAttributes(intArrayOf(androidx.appcompat.R.attr.actionBarSize)).use { it.getDimensionPixelSize(0, 0) }

    /** Draws everything as it is now. */
    private fun refresh() {
        if (!::content.isInitialized) return
        content.removeAllViews()
        content.setPadding(dp(20), dp(4), dp(20), dp(24))
        content.addView(body(R.string.agent_access_intro))
        content.addView(heading(R.string.agent_access_section_capabilities))
        for (capability in Capability.entries.filter { it.risk != Risk.NONE }) {
            content.addView(capabilityRow(capability))
            content.addView(divider())
        }
        content.addView(heading(R.string.agent_access_section_shell))
        content.addView(body(R.string.agent_access_shell_intro))
        val entries = allowlist.entries().sorted()
        if (entries.isEmpty()) content.addView(body(R.string.agent_access_shell_none))
        for (entry in entries) content.addView(allowedCommand(entry))
        addDecisions()
        addMemory()
        content.addView(heading(R.string.prompt_section))
        content.addView(body(R.string.prompt_section_intro))
        content.addView(text(promptState(), 13f, secondary()))
        content.addView(action(R.string.prompt_show) { showPrompt() })
        content.addView(heading(R.string.agent_access_section_reset))
        content.addView(action(R.string.agent_access_reset) { confirmReset() })
    }

    /** One capability: what it is for, the user's answer, and what Android still needs. */
    private fun capabilityRow(capability: Capability): View = column().apply {
        setPadding(0, dp(12), 0, dp(12))
        addView(text(CapabilityText.label(this@AgentAccessActivity, capability).replaceFirstChar { it.titlecase() }, 16f, primary(), bold = true))
        addView(text(getString(R.string.agent_consent_text, CapabilityText.purpose(this@AgentAccessActivity, capability)), 13f, secondary()))
        addView(action(decision(capability)) { askDecision(capability) })
        androidSide(capability)?.let { addView(it) }
    }

    private fun decision(capability: Capability): String = answer(consent.choice(capability))

    private fun answer(consent: Consent): String = getString(
        when (consent) {
            Consent.ASK -> R.string.agent_access_ask
            Consent.ALLOW -> R.string.agent_access_allowed
            Consent.DENY -> R.string.agent_access_never
        },
    )

    private fun askDecision(capability: Capability) {
        // What reaches other people or runs as a command is confirmed on every use; there is no allowing it for good.
        val choices = AccessState.choices(capability)
        val builder = AlertDialog.Builder(this)
            .setTitle(CapabilityText.label(this, capability).replaceFirstChar { it.titlecase() })
            .setItems(choices.map(::answer).toTypedArray()) { _, which ->
                consent.set(capability, choices[which])
                if (capability == Capability.DECISIONS && choices[which] == Consent.DENY) {
                    AgentRuntimeProvider.peek()?.invalidateSuggestions()
                }
                refresh()
            }
        if (capability.risk == Risk.CRITICAL) builder.setMessage(R.string.agent_access_always_note)
        builder.show()
    }

    /** What Android itself still has to say about it; null when Android is asked nothing. */
    private fun androidSide(capability: Capability): View? {
        val block = column().apply { setPadding(0, dp(2), 0, 0) }
        when {
            capability.permissions.isNotEmpty() && capability.grant == Grant.RUNTIME ->
                if (granted(capability)) {
                    block.addView(body(R.string.agent_access_android_ok))
                } else {
                    block.addView(body(R.string.agent_access_android_missing))
                    block.addView(action(R.string.agent_access_ask_android) { askAndroid(capability) })
                }

            capability.permissions.isNotEmpty() -> {
                if (granted(capability)) {
                    block.addView(body(R.string.agent_access_android_ok))
                } else {
                    // Android would not so much as show a dialog for these; the grant comes from a computer.
                    block.addView(body(R.string.agent_access_adb_hint))
                    val commands = capability.permissions.joinToString("\n") { AccessState.grantCommand(packageName, it) }
                    block.addView(text(commands, 12f, primary(), monospace = true))
                    block.addView(action(R.string.agent_access_copy) { copy(commands) })
                }
            }

            capability == Capability.ACCESSIBILITY -> {
                val on = AgentAccessibilityService.enabled(this)
                block.addView(body(if (on) R.string.agent_access_service_on else R.string.agent_access_service_off))
                if (!on) {
                    block.addView(action(R.string.agent_access_open_accessibility) { AgentAccessibilityService.openSettings(this) })
                    block.addView(body(R.string.agent_access_restricted_hint))
                }
            }

            capability == Capability.NOTIFICATIONS -> {
                // Android is asked nothing here: the user switches the listener on in the phone's own list.
                val on = NotificationInbox.enabled(this)
                block.addView(body(if (on) R.string.agent_access_listener_on else R.string.agent_access_listener_off))
                if (!on) block.addView(action(R.string.agent_access_open_notifications) { NotificationInbox.openSettings(this) })
            }

            capability == Capability.SCREEN -> block.addView(
                body(
                    when {
                        AgentAccessibilityService.enabled(this) -> R.string.agent_access_screen_service
                        AgentRuntimeProvider.shell(this).state() == ShellState.READY -> R.string.agent_access_screen_shizuku
                        else -> R.string.agent_access_screen_off
                    },
                ),
            )

            capability == Capability.ONLINE_MODEL -> block.addView(
                body(
                    if (ModelPrefsStore.getOnlineApiKey(this) != null) R.string.agent_access_online_key_saved
                    else R.string.agent_access_online_key_missing,
                ),
            )

            capability == Capability.DECISIONS -> block.addView(
                body(
                    if (ModelPrefsStore.getOpenRouterApiKey(this) != null) R.string.agent_access_decision_key_saved
                    else R.string.agent_access_decision_key_missing,
                ),
            )

            capability == Capability.SHELL -> {
                val state = AgentRuntimeProvider.shell(this).state()
                block.addView(
                    body(
                        when (state) {
                            ShellState.NOT_INSTALLED -> R.string.agent_access_shizuku_missing
                            ShellState.NOT_RUNNING -> R.string.agent_access_shizuku_not_running
                            ShellState.NO_PERMISSION -> R.string.agent_access_shizuku_denied
                            ShellState.READY -> R.string.agent_access_shizuku_ready
                        },
                    ),
                )
                when (state) {
                    ShellState.NOT_RUNNING -> block.addView(action(R.string.agent_access_shizuku_open) { openShizuku() })
                    ShellState.NO_PERMISSION -> block.addView(action(R.string.agent_access_shizuku_allow) { allowShizuku() })
                    else -> Unit
                }
            }
        }
        return block.takeIf { it.childCount > 0 }
    }

    /** What the agent remembers: each with a way to forget it, and a way to forget everything. */
    private fun addMemory() {
        content.addView(heading(R.string.agent_access_section_memory))
        content.addView(body(R.string.agent_access_memory_intro))
        val store = AgentRuntimeProvider.memoryStore(this)
        val memories = store.all()
        if (memories.isEmpty()) {
            content.addView(body(R.string.agent_access_memory_none))
            return
        }
        content.addView(text(getString(R.string.agent_access_memory_count, memories.size), 12f, secondary()))
        for (entry in memories) {
            content.addView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(text(entry.text, 14f, primary()), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(action(R.string.agent_access_memory_forget) {
                        store.remove(entry.id)
                        refresh()
                    })
                },
            )
        }
        content.addView(action(R.string.agent_access_memory_forget_all) { confirmForgetAll() })
    }

    private fun confirmForgetAll() {
        AlertDialog.Builder(this)
            .setTitle(R.string.agent_access_memory_forget_all)
            .setMessage(R.string.agent_access_memory_forget_all_confirm)
            .setPositiveButton(R.string.agent_access_memory_forget_all) { dialog, _ ->
                dialog.dismiss()
                AgentRuntimeProvider.memoryStore(this).clear()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .show()
    }

    private fun allowedCommand(prefix: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        addView(
            text(prefix, 14f, primary(), monospace = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(action(R.string.agent_access_remove) {
            allowlist.remove(prefix)
            refresh()
        })
    }

    // ---- the rules -------------------------------------------------------------

    /** The rules the agent wrote: how many calls they made today, then each with its switch and a box to try it on. */
    private fun addDecisions() {
        content.addView(heading(R.string.agent_access_section_decisions))
        val prefs = ModelPrefsStore.prefs(this)
        content.addView(MaterialSwitch(this).apply {
            text = getString(R.string.recovery_title)
            isEnabled = consent.choice(Capability.DECISIONS) != Consent.DENY
            isChecked = isEnabled && prefs.getBoolean(ChatRecovery.KEY, false)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean(ChatRecovery.KEY, on).apply()
                if (!on) AgentRuntimeProvider.peek()?.recovery?.invalidate()
            }
        })
        content.addView(body(R.string.recovery_description))
        content.addView(MaterialSwitch(this).apply {
            text = getString(R.string.reply_choices_title)
            isEnabled = consent.choice(Capability.DECISIONS) != Consent.DENY
            isChecked = isEnabled && prefs.getBoolean(ReplyChoices.KEY, false)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean(ReplyChoices.KEY, on).apply()
                if (!on) AgentRuntimeProvider.peek()?.replyChoices?.invalidate()
            }
        })
        content.addView(body(R.string.reply_choices_description))
        content.addView(body(R.string.agent_access_decisions_intro))
        val ledger = AgentRuntimeProvider.decisionLedger(this)
        content.addView(
            text(getString(R.string.agent_access_decision_calls, ledger.remoteCalls(), DecisionEngine.DAILY_REMOTE_CALLS), 12f, secondary()),
        )
        drawn = AgentRuntimeProvider.decisionsIfMade()?.lastChange?.value ?: -1L
        val rules = AgentRuntimeProvider.decisionStore(this).list()
        if (rules.isEmpty()) {
            content.addView(body(R.string.agent_access_decisions_none))
            return
        }
        for (rule in rules) content.addView(decisionRow(rule, ledger))
    }

    private fun decisionRow(rule: DecisionStore.Rule, ledger: DecisionLedger): View = column().apply {
        setPadding(0, dp(12), 0, dp(12))
        addView(
            LinearLayout(this@AgentAccessActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(text(rule.name, 16f, primary(), bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(
                    MaterialSwitch(this@AgentAccessActivity).apply {
                        contentDescription = getString(R.string.agent_access_decision_switch, rule.name)
                        isChecked = ledger.isEnabled(rule.name)
                        setOnCheckedChangeListener { _, checked ->
                            AgentRuntimeProvider.setRuleEnabled(this@AgentAccessActivity, rule.name, checked)
                        }
                    },
                )
            },
        )
        addView(text(rule.description, 13f, secondary()))
        addView(text(getString(R.string.agent_access_decision_reads, rule.on.joinToString(", ")), 12f, secondary()))
        if (rule.filterText.isNotEmpty()) addView(text(getString(R.string.agent_access_decision_only, rule.filterText), 12f, secondary()))
        addView(text(getString(R.string.decision_sends, AgentRuntimeProvider.whereJudged(this@AgentAccessActivity, rule)), 12f, secondary()))
        val acts = rule.actions.entries.joinToString("; ") { (label, action) -> "$label=${action.kind}:${action.text}" }
        addView(text(getString(R.string.agent_access_decision_acts, acts), 12f, secondary()))
        val fired = ledger.lastFired(rule.name)
        addView(
            text(
                if (fired == null) {
                    getString(R.string.agent_access_decision_never)
                } else {
                    getString(
                        R.string.agent_access_decision_last,
                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(fired)),
                        ledger.timesFired(rule.name),
                    )
                },
                12f,
                secondary(),
            ),
        )

        // A box to try it on: the rule judges the text, and nothing is done about the verdict.
        val kind = rule.on.first()
        val verdict = text("", 12f, primary()).apply { visibility = View.GONE }
        addView(
            TextInputEditText(this@AgentAccessActivity).apply {
                hint = getString(R.string.agent_access_decision_try_hint, kind)
                setHintTextColor(secondary())
                setTextColor(primary())
                textSize = 13f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                maxLines = 3
                isSingleLine = false
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = ContextCompat.getDrawable(this@AgentAccessActivity, R.drawable.bg_settings_code_surface)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                }
                setText(trialText)
                doAfterTextChanged { trialText = text?.toString().orEmpty() }
                setOnFocusChangeListener { _, hasFocus ->
                    if (!hasFocus && pendingRedraw) {
                        pendingRedraw = false
                        refresh()
                    }
                }
            },
        )
        addView(action(R.string.agent_access_decision_try) { tryRule(rule, kind, verdict) })
        lastTrial?.takeIf { it.first == rule.name }?.let { shown ->
            verdict.visibility = View.VISIBLE
            verdict.text = shown.second
        }
        addView(verdict)
    }

    /** Tries [rule] on the box's text, as an event of [kind]; nothing is done about the verdict. */
    private fun tryRule(rule: DecisionStore.Rule, kind: String, verdict: TextView) {
        val text = trialText.trim()
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.agent_access_decision_try_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val ruleName = rule.name
        verdict.visibility = View.VISIBLE
        verdict.text = getString(R.string.agent_access_decision_trying)
        lifecycleScope.launch {
            val shown = try {
                describe(AgentRuntimeProvider.decisions(this@AgentAccessActivity).tryRule(rule, kind, text, byUser = true))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                getString(R.string.agent_access_decision_try_failed, e.message ?: e.javaClass.simpleName)
            }
            if (isDestroyed || isFinishing) return@launch
            lastTrial = ruleName to shown
            // A verdict the rule waited for redrew the rows meanwhile; this one has been replaced.
            if (!verdict.isAttachedToWindow) refresh() else verdict.text = shown
        }
    }

    private fun describe(trial: DecisionEngine.Trial): String {
        val verdict = trial.verdict
        if (verdict !is Verdict.Decided) return getString(R.string.agent_access_decision_no_verdict, (verdict as Verdict.None).why)
        val action = trial.action?.let { "${it.kind}: ${it.text}" } ?: getString(R.string.agent_access_decision_would_nothing)
        return getString(
            R.string.agent_access_decision_would,
            verdict.label,
            "${(verdict.confidence * 100).toInt()}%",
            action,
            verdict.reason,
        )
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle(R.string.agent_access_reset)
            .setMessage(R.string.agent_access_reset_confirm)
            .setPositiveButton(R.string.agent_access_reset) { dialog, _ ->
                dialog.dismiss()
                consent.clear()
                allowlist.entries().forEach(allowlist::remove)
                refresh()
            }
            .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .show()
    }

    /** The agent's own system prompt, which it may rewrite; the same file the runtime reads. */
    private val prompt by lazy { AgentRuntimeProvider.agentPrompt(this) }

    private fun promptState(): String =
        if (prompt.isBuiltin) getString(R.string.prompt_builtin) else getString(R.string.prompt_changed, prompt.current().length)

    /** The prompt as it stands, to read and copy; the built-in one can be put back, or the text before the last change. */
    private fun showPrompt() {
        val earlier = prompt.history().firstOrNull()
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.prompt_section)
            .setView(
                ScrollView(this).apply {
                    addView(text(prompt.current(), 13f, primary(), monospace = true).apply { setPadding(dp(20), dp(8), dp(20), dp(8)) })
                },
            )
            .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
        if (earlier != null) {
            builder.setNeutralButton(R.string.prompt_earlier) { dialog, _ ->
                dialog.dismiss()
                prompt.restore(earlier)
                refresh()
            }
        }
        if (!prompt.isBuiltin) {
            builder.setPositiveButton(R.string.prompt_reset) { dialog, _ ->
                dialog.dismiss()
                prompt.reset()
                refresh()
            }
        }
        builder.show()
    }

    private fun granted(capability: Capability): Boolean =
        capability.permissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun askAndroid(capability: Capability) {
        try {
            permissionLauncher.launch(capability.permissions.toTypedArray())
        } catch (e: Exception) {
            Log.w(TAG, "Android could not be asked for ${capability.name}: ${e.javaClass.simpleName}")
        }
    }

    private fun allowShizuku() {
        try {
            CriticalLog.log("shizuku", "the user asked Shizuku to let the app in")
            Shizuku.requestPermission(REQUEST_SHIZUKU)
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku could not be asked: ${e.javaClass.simpleName}")
            CriticalLog.log("shizuku", "Shizuku could not be asked: ${e.javaClass.simpleName}")
        }
    }

    private fun openShizuku() {
        try {
            packageManager.getLaunchIntentForPackage(ShizukuShell.SHIZUKU_PACKAGE)?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        } catch (_: Exception) {
        }
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("adb", text))
        Toast.makeText(this, R.string.agent_access_copied, Toast.LENGTH_SHORT).show()
    }

    // ---- small parts ------------------------------------------------------------

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun primary() = ContextCompat.getColor(this, R.color.settings_text_primary)

    private fun secondary() = ContextCompat.getColor(this, R.color.settings_text_secondary)

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false, monospace: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        typeface = when {
            monospace -> Typeface.MONOSPACE
            bold -> Typeface.DEFAULT_BOLD
            else -> Typeface.DEFAULT
        }
        // A command to type into a computer should be copyable as it stands.
        setTextIsSelectable(monospace)
    }

    private fun body(resource: Int) = text(getString(resource), 13f, secondary())

    private fun heading(resource: Int) = text(getString(resource), 13f, secondary(), bold = true).apply {
        setPadding(0, dp(20), 0, dp(4))
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(ContextCompat.getColor(this@AgentAccessActivity, R.color.settings_divider))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun action(resource: Int, onClick: (View) -> Unit) = action(getString(resource), onClick)

    private fun action(label: String, onClick: (View) -> Unit): MaterialButton =
        MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = label
            contentDescription = label
            setOnClickListener(onClick)
        }

    companion object {
        /** Set when the agent's request_access opened this screen: Shizuku's question is raised at once. */
        const val EXTRA_ASK_SHIZUKU = "ask_shizuku"

        const val TAG = "MobiInferAgentAccess"
        const val REQUEST_SHIZUKU = 7401
    }
}
