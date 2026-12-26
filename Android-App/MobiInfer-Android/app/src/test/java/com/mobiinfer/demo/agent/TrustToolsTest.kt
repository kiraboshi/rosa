package com.mobiinfer.demo.agent

import com.mobiinfer.demo.agent.ui.UiPanelPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Locale

/** The parts of the first build that have no Android in them. */
class TrustToolsTest {

    // ---- the same failure again and again ----

    @Test
    fun theThirdSameFailureCarriesAWordToTheModel() {
        val guard = RepeatGuard()
        val refused = "Shizuku is running, but this app has not been allowed to use it."
        assertNull(guard.failed("shell_exec", refused))
        // The same words with other spacing is the same failure.
        assertNull(guard.failed("shell_exec", "Shizuku is running,  but   this app has not been allowed to use it.\n"))
        val third = guard.failed("shell_exec", refused)!!
        assertTrue(third.startsWith(refused))
        assertTrue(third.contains("[shell_exec has failed 3 times in this run with this same error"))
        assertTrue(guard.failed("shell_exec", refused)!!.contains("4 times"))

        // Another failure, or the same one from another tool, is counted from the start.
        assertNull(guard.failed("shell_exec", "Shizuku stopped answering"))
        assertNull(guard.failed("web_search", refused))
    }

    // ---- what the agent is told about itself ----

    private val facts = SelfKnowledge.Facts(
        modelId = "qwen4-35b-a3b-q4k",
        modelName = "Qwen4-35B-A3B",
        modelLoaded = true,
        contextTokens = 65536,
        backend = "Hexagon NPU v81",
        where = SelfKnowledge.Where.PHONE,
        onlineModel = "deepseek-flash",
        phone = "Samsung SM-F971B named \"Kira's Z Fold8\", Android 17",
    )

    @Test
    fun thePromptSaysWhichModelAnswersAndWhereItRuns() {
        val lines = SelfKnowledge.lines(facts)
        assertEquals("Your replies are written on this phone by Qwen4-35B-A3B (qwen4-35b-a3b-q4k), not by a model on a server.", lines[0])
        assertEquals("That model holds at most 65536 tokens of context and runs on the Hexagon NPU v81. model_status says what it is doing now: speed, memory and the cache.", lines[1])
        assertTrue(lines[2].startsWith("This app keeps its chats, the agent's own files and each chat's KV cache in its private storage"))
        assertTrue(lines[2].contains("at most as long as the context"))
        assertEquals("The phone is a Samsung SM-F971B named \"Kira's Z Fold8\", Android 17.", lines[3])
        // The app itself is spoken of only when it is known.
        assertEquals(4, lines.size)
        val withApp = SelfKnowledge.lines(facts.copy(app = "Kira's fork, version 1"))
        assertEquals("The app is Kira's fork, version 1.", withApp[4])
    }

    @Test
    fun onlineItSaysSoAndSaysWhatThePhoneIsDoing() {
        val online = SelfKnowledge.lines(facts.copy(where = SelfKnowledge.Where.ONLINE))
        assertEquals(
            "Your replies in this conversation are written by the online model deepseek-flash over the internet; " +
                "the phone's own model, Qwen4-35B-A3B (qwen4-35b-a3b-q4k), is loaded and idle.",
            online[0],
        )
        assertTrue(SelfKnowledge.lines(facts.copy(where = SelfKnowledge.Where.ONLINE, modelLoaded = false))[0].endsWith("is not loaded."))
    }

    @Test
    fun withNoModelChosenItSaysThatAndNoMore() {
        val lines = SelfKnowledge.lines(facts.copy(modelId = null, modelName = null, phone = null))
        assertEquals(2, lines.size)
        assertEquals("Your replies are written on this phone by the phone's model (none chosen yet), not by a model on a server.", lines[0])
    }

    @Test
    fun aNumberFromMemoryIsSaidToBeOne() {
        val prompt = SystemPromptBuilder.build(SystemPromptBuilder.Options())
        assertTrue(prompt.contains("Say when a figure such as a price or a version is from memory and may be out of date"))
    }

    // ---- a question answered by typing ----

    @Test
    fun textTypedWhileAQuestionIsOpenAnswersItAndClosesWhatWasShown() = runBlocking {
        val questions = OpenQuestions()
        val screen = CompletableDeferred<String?>()
        var dismissed = 0
        // Nothing is open yet: the text is not swallowed.
        assertFalse(questions.answer("too early"))

        val asking = async(Dispatchers.Unconfined) { questions.ask({ screen.await() }) { dismissed++ } }
        withTimeout(5_000) { while (!questions.answer("blue")) delay(5) }
        assertEquals("blue", withTimeout(5_000) { asking.await() })
        assertEquals(1, dismissed)
        // Closed now: a later text is left alone.
        assertFalse(questions.answer("late"))
    }

    @Test
    fun theScreensOwnAnswerIsTakenWhenItComesFirst() = runBlocking {
        val questions = OpenQuestions()
        var dismissed = 0
        val answer = questions.ask({ "from the screen" }) { dismissed++ }
        assertEquals("from the screen", answer)
        assertEquals(0, dismissed)
        assertFalse(questions.answer("after it closed"))
    }

    // ---- the tools about the agent itself ----

    private class Fakes {
        var opened: AccessKind? = null
        var agreed = false
        var confirmations = 0
        val tools = StatusTools(
            status = {
                mapOf(
                    "state" to mapOf("name" to "ready"),
                    "model" to mapOf("id" to "qwen4-35b-a3b-q4k", "name" to "Qwen4-35B-A3B", "quant" to "Q4_K", "backend" to "Hexagon NPU", "contextSize" to 65536),
                    "decode" to mapOf("tokensPerSecond" to 14.23, "firstTokenMs" to 1400L, "total" to 6800L, "tokens" to 112L),
                    "memory" to mapOf("availableMb" to 1126L),
                    "moe" to mapOf("ready" to true, "kvOffloadedBytes" to 153_092_096L, "kvTrimmedBytes" to 0L, "pressure" to "flash", "hitRate" to 0.97),
                    "kvStore" to mapOf("entryCount" to 8, "maxEntries" to 12, "totalBytes" to 1_449_551_463L),
                    "online" to mapOf("route" to "on_device", "settings" to mapOf("model" to "deepseek-flash")),
                    "phone" to "Samsung SM-F971B named \"Kira's Z Fold8\", Android 17",
                    "lastCall" to mapOf(
                        "model" to mapOf("kind" to "on_device", "id" to "qwen4-35b-a3b-q4k", "label" to "qwen4-35b-a3b-q4k"),
                        "promptTokens" to 6800, "completionTokens" to 112, "ok" to true,
                    ),
                    "app" to "Kira's fork of MobiInfer for Android, version 0.5.12-debug, installed 2026-12-26 10:06",
                )
            },
            route = { SelfKnowledge.Where.PHONE },
            setRoute = { "switched to $it" },
            openAccess = { kind ->
                opened = kind
                "opened $kind"
            },
            confirm = { _, _ ->
                confirmations++
                agreed
            },
        )

        suspend fun call(name: String, vararg arguments: Pair<String, Any?>): String =
            tools.all.first { it.name == name }.execute(ToolCallContext("c1", AgentArgs(mapOf(*arguments))) {}).text
    }

    @Test
    fun accessIsOpenedOnlyOnceTheUserSaysYes() = runBlocking {
        val f = Fakes()
        assertEquals("The user did not agree, so nothing was opened.", f.call("request_access", "for" to "shizuku"))
        assertNull(f.opened)
        f.agreed = true
        assertEquals("opened SHIZUKU", f.call("request_access", "for" to "shizuku"))
        assertEquals(2, f.confirmations)
        // The word a failing tool used is enough to find the way in.
        assertEquals(AccessKind.ACCESSIBILITY, AccessKind.named("Screen"))
        assertEquals(AccessKind.ACCESSIBILITY, AccessKind.named("ui"))
        assertEquals(AccessKind.LOGS, AccessKind.named("log"))
        // The word for notifications opens the phone's own setting now, where the listener is switched on.
        assertEquals(AccessKind.NOTIFICATIONS, AccessKind.named("notifications"))
        // Every word the schema offers the model names a kind.
        assertTrue(f.tools.all.first { it.name == "request_access" }.parameters.contains(AccessKind.NAMES.joinToString("\",\"", "\"", "\"")))
        assertEquals(
            setOf(AccessKind.SHIZUKU, AccessKind.ACCESSIBILITY, AccessKind.LOGS, AccessKind.SETTINGS, AccessKind.NOTIFICATIONS, AccessKind.ACCESS),
            AccessKind.NAMES.map { AccessKind.named(it) }.toSet(),
        )
    }

    @Test
    fun modelStatusPutsTheReadingsIntoLines() = runBlocking {
        val text = Fakes().call("model_status")
        assertEquals(
            listOf(
                "Model: Qwen4-35B-A3B Q4_K (qwen4-35b-a3b-q4k), ready, on the Hexagon NPU.",
                "Context: at most 65536 tokens, 6912 in use in the last call.",
                "Speed: 14.2 tokens a second, first token after 1.4 s.",
                "Memory: about 1.1 GB free on the phone.",
                "KV cache: 146 MB of it moved to flash; pressure flash. The NPU's expert window serves 97% of lookups.",
                "KV snapshots on disk: 8 of at most 12, 1382 MB in all.",
                "Answers now: the phone's own model; an online model is saved for this app.",
                "Last call in the app: the phone's model read 6800 tokens of context and wrote 112.",
                "Phone: Samsung SM-F971B named \"Kira's Z Fold8\", Android 17.",
                "App: Kira's fork of MobiInfer for Android, version 0.5.12-debug, installed 2026-12-26 10:06.",
            ),
            text.lines(),
        )
    }

    @Test
    fun modelStatusKeepsItsReadingsAsDataForAPanel() = runBlocking {
        val reading = mapOf("state" to mapOf("tokensPerSecond" to 14.2), "phone" to "A phone")
        val result = StatusTools({ reading }, { SelfKnowledge.Where.PHONE }, { "" }, { "" }, { _, _ -> false }).all[0]
            .execute(ToolCallContext("c", AgentArgs(emptyMap())) {})

        assertEquals(reading, result.details)
        assertTrue(UiPanelPolicy.forPanel(result).startsWith("""{"state":{"tokensPerSecond":14.2},"phone":"A phone"}"""))
    }

    @Test
    fun withNothingLoadedModelStatusSaysThat() = runBlocking {
        val tools = StatusTools({ mapOf("state" to mapOf("name" to "uninitialized"), "phone" to "A phone") }, { SelfKnowledge.Where.PHONE }, { "" }, { "" }, { _, _ -> false })
        assertEquals(
            "Model: none is loaded on the phone. The engine is uninitialized.\nAnswers now: the phone's own model (no online model is set up).\nPhone: A phone.",
            tools.all[0].execute(ToolCallContext("c", AgentArgs(emptyMap())) {}).text,
        )
    }

    @Test
    fun theRouteIsGivenToTheSwitchAndEachToolSaysWhatItTakes() = runBlocking {
        val f = Fakes()
        assertEquals("switched to ONLINE", f.call("set_model_route", "to" to "online"))
        assertEquals("switched to PHONE", f.call("set_model_route", "to" to "phone"))
        for (tool in f.tools.all) assertTrue(tool.name, tool.parameters.contains("\"additionalProperties\":false"))
        assertEquals(listOf("model_status", "set_model_route", "request_access"), f.tools.all.map { it.name })
        assertEquals(listOf("Model status", "Switch model", "Request access"), f.tools.all.map { it.label })
    }

    @Test
    fun aWordThatNamesNeitherRouteSwitchesNothing() = runBlocking {
        val f = Fakes()
        assertEquals("Nothing changed: \"to\" has to be \"online\" or \"phone\".", f.call("set_model_route", "to" to "cloud"))
        // Case and spacing are forgiven.
        assertEquals("switched to ONLINE", f.call("set_model_route", "to" to " Online "))
    }

    @Test
    fun figuresAreWrittenWithADotWhateverThePhonesLanguage() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val text = ModelStatusText.format(
                mapOf(
                    "decode" to mapOf("tokensPerSecond" to 14.24, "firstTokenMs" to 1400L),
                    "moe" to mapOf("ready" to true, "pressure" to "ok", "hitRate" to 0.97),
                ),
            )
            assertEquals(
                listOf("Speed: 14.2 tokens a second, first token after 1.4 s.", "KV cache: all of it in memory; pressure ok. The NPU's expert window serves 97% of lookups."),
                text.lines().filter { it.startsWith("Speed") || it.startsWith("KV cache") },
            )
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun nothingIsSaidOfACallThatWasNeverMade() {
        val text = ModelStatusText.format(
            mapOf(
                "model" to mapOf("id" to "m", "backend" to "Hexagon NPU", "contextSize" to 32768),
                "decode" to mapOf("total" to 0, "tokens" to 0),
                "memory" to mapOf("availableMb" to 312),
            ),
        )
        assertEquals(
            listOf("Model: m, on the Hexagon NPU.", "Context: at most 32768 tokens.", "Memory: about 312 MB free on the phone.", "Answers now: the phone's own model (no online model is set up)."),
            text.lines(),
        )
    }

    @Test
    fun aCallThatFailedOrFellBackIsSaidTo() {
        fun last(ok: Boolean, fellBack: Boolean) =
            mapOf("lastCall" to mapOf("model" to mapOf("kind" to "online"), "promptTokens" to 900, "completionTokens" to 0, "ok" to ok, "fellBack" to fellBack))
        assertEquals(
            "Last call in the app: the online model read 900 tokens of context and wrote 0; it failed.",
            ModelStatusText.format(last(ok = false, fellBack = false)).lines().last(),
        )
        assertEquals(
            "Last call in the app: the online model read 900 tokens of context and wrote 0; " +
                "it failed before its first token, and the phone's model answered instead.",
            ModelStatusText.format(last(ok = false, fellBack = true)).lines().last(),
        )
    }

    // ---- HTTP ----

    private val url = "https://example.com/page".toHttpUrl()

    @Test
    fun aBodyTheRequestAskedToHaveCompressedIsReadAsText() = runBlocking {
        val text = "{\"query\":{\"original\":\"gzip\"}}".repeat(200)
        val packed = Buffer().also { sink -> GzipSink(sink).buffer().use { it.writeUtf8(text) } }.readByteArray()
        val fake = FakeHttp { request -> raw(request, 200, packed, "Content-Encoding" to "gzip") }

        val reply = AgentHttp(fake, openGuard()).get(url, mapOf("Accept-Encoding" to "gzip"))

        assertEquals(text, String(reply.body))
        assertFalse(reply.truncated)
        // The limit is on what is read, not on what was sent.
        val cut = AgentHttp(fake, openGuard()).get(url, mapOf("Accept-Encoding" to "gzip"), maxBytes = 1_000)
        assertTrue(cut.truncated)
        assertEquals(1_000, cut.body.size)
    }

    @Test
    fun theSearchLeavesCompressionToTheClientAndSaysWhatCameBack() = runBlocking {
        val key = "k" + "e".repeat(24)
        val fake = FakeHttp { request -> ok(request, "<html>blocked $key</html>", "Content-Type" to "text/html") }
        val search = BraveSearch(AgentHttp(fake, openGuard())) { key }

        val error = assertThrows(IOException::class.java) { runBlocking { search.search("test", count = 1) } }

        assertEquals("Brave answered HTTP 200 with something that is not JSON; type text/html; it starts: <html>blocked ***</html>", error.message)
        assertNull(fake.requests.single().header("Accept-Encoding"))
    }
}
