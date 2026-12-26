package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.device.AccessPrompter
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityGuard
import com.mobiinfer.demo.agent.device.CalendarEvent
import com.mobiinfer.demo.agent.device.Call
import com.mobiinfer.demo.agent.device.ContentActions
import com.mobiinfer.demo.agent.device.ConsentStore
import com.mobiinfer.demo.agent.device.DeviceActions
import com.mobiinfer.demo.agent.device.FakePreferences
import com.mobiinfer.demo.agent.device.Message
import com.mobiinfer.demo.agent.device.PersonalActions
import com.mobiinfer.demo.agent.device.Posted
import com.mobiinfer.demo.agent.device.Photo
import kotlinx.coroutines.CancellationException

/**
 * A script's stand-in, for tests of what is around the engine. Each line
 * `tool <name> | <description>` registers a tool; a call answers with what it
 * heard; the word THROW in the code fails the load.
 */
internal class FakeEngine(val bridge: PluginBridge) : ScriptEngine {
    var closed = false
    var calls = 0

    override suspend fun load(code: String, register: (ScriptTool) -> Unit) {
        if (code.contains("THROW")) throw IllegalArgumentException("main.js, line 1: Error: set up wrong")
        for (line in code.lines()) {
            if (!line.startsWith("tool ")) continue
            val name = line.removePrefix("tool ").substringBefore('|').trim()
            register(ScriptTool(name, line.substringAfter('|').trim(), """{"type":"object"}"""))
        }
    }

    override suspend fun call(name: String, arguments: String): String {
        // As the real engine does once it is closed.
        if (closed) throw CancellationException("Already closed.")
        calls++
        if (name.startsWith("broken")) throw IllegalArgumentException("Error: it is broken")
        return "$name heard $arguments"
    }

    override fun close() {
        closed = true
    }
}

internal class FakeEngines : ScriptEngines {
    val made = ArrayList<FakeEngine>()

    override fun create(bridge: PluginBridge): ScriptEngine = FakeEngine(bridge).also { made += it }
}

/** The bridge as the tests see it: it remembers, and answers with one thing. */
internal class RecordingBridge(override val capabilities: Set<Capability> = emptySet()) : PluginBridge {
    val calls = ArrayList<String>()
    var resets = 0

    override suspend fun device(module: String, method: String, args: Map<String, Any?>): Any? {
        calls += "device $module.$method ${AgentJson.write(args)}"
        return "Done on the phone."
    }

    override suspend fun android(operation: String, args: Map<String, Any?>): Any? {
        calls += "android $operation ${AgentJson.write(args)}"
        return "done"
    }

    override fun log(text: String) {
        calls += "log $text"
    }

    override fun reset() {
        resets++
    }
}

/** Plays the user: answers approvals and questions in order and remembers what was shown. */
internal class Screen : AccessPrompter {
    val approvals = ArrayList<Triple<String, List<Pair<String, String>>, String>>()
    val confirmations = ArrayList<Pair<String, List<Pair<String, String>>>>()
    val asked = ArrayList<Capability>()
    var approves = true
    var confirms = true
    var androidAllows = true

    override suspend fun ask(capability: Capability): AccessPrompter.Answer {
        asked += capability
        return AccessPrompter.Answer.ONCE
    }

    override suspend fun requestPermissions(capability: Capability): Boolean = androidAllows

    override suspend fun approve(title: String, lines: List<Pair<String, String>>, source: String): Boolean {
        approvals += Triple(title, lines, source)
        return approves
    }

    override suspend fun confirm(title: String, lines: List<Pair<String, String>>): Boolean {
        confirmations += title to lines
        return confirms
    }

    override suspend fun askQuestion(question: String, options: List<String>): String? = null
}

/** A guard whose decisions live in memory and whose user is [screen]. */
internal fun guardWith(screen: Screen?, consent: ConsentStore = ConsentStore(FakePreferences())): CapabilityGuard =
    CapabilityGuard(consent, { true }, screen)

/** The labels the approval dialogs show, as plain words. */
internal val PLAIN_TEXTS = ExtensionTools.Texts(
    installPlugin = "Install plugin \"%s\"?",
    changePlugin = "Change plugin \"%s\"?",
    enablePlugin = "Switch plugin \"%s\" back on?",
    saveSkill = "Save skill \"%s\"?",
    deleteSkill = "Delete skill \"%s\"?",
    writeInstructions = "Change the agent's standing instructions?",
    writePrompt = "Change the agent's system prompt?",
    version = "Version",
    whatItDoes = "What it does",
    capabilities = "Capabilities",
    secrets = "Secrets it may use",
    source = "Source",
    replace = "Replaces what is there",
    append = "Added after what is there",
)

/** The phone as far as a test needs it that only names tools: every call fails, since none should be made. */
internal object NoDeviceActions : DeviceActions {
    private fun never(what: String): Nothing = throw AssertionError("The test had no phone to $what on")

    override suspend fun openApp(query: String): String = never("open an app")
    override suspend fun openUrl(url: String): String = never("open a link")
    override suspend fun share(text: String, subject: String?): String = never("share")
    override suspend fun setAlarm(hour: Int, minute: Int, message: String?): String = never("set an alarm")
    override suspend fun startTimer(seconds: Int, label: String?): String = never("start a timer")
    override suspend fun notify(title: String, text: String): String = never("notify")
    override suspend fun clipboardRead(): String = never("read the clipboard")
    override suspend fun clipboardWrite(text: String): String = never("write the clipboard")
    override suspend fun setTorch(on: Boolean): String = never("switch the torch")
    override suspend fun vibrate(milliseconds: Int): String = never("vibrate")
    override suspend fun deviceInfo(): String = never("read the device")
}

internal object NoPersonalActions : PersonalActions {
    private fun never(what: String): Nothing = throw AssertionError("The test had no phone to $what on")

    override suspend fun location(): String = never("locate")
    override suspend fun findContact(query: String): String = never("find a contact")
    override suspend fun calendarEvents(from: Long, to: Long): String = never("read the calendar")
    override suspend fun addCalendarEvent(event: CalendarEvent): String = never("add an event")
    override suspend fun sendSms(to: String, text: String): String = never("send a text")
    override suspend fun takePhoto(front: Boolean): Photo? = never("take a photo")
    override suspend fun speak(text: String): Unit = never("speak")
    override suspend fun listen(seconds: Int): String? = never("listen")
}

internal object NoContentActions : ContentActions {
    private fun never(what: String): Nothing = throw AssertionError("The test had no phone to $what on")

    override suspend fun sms(limit: Int, with: String?): List<Message> = never("read messages on")
    override suspend fun calls(limit: Int): List<Call> = never("read the call log on")
    override suspend fun listenerOn(): Boolean = never("hear of notifications on")
    override suspend fun notifications(limit: Int, of: String?): List<Posted> = never("read notifications on")
}
