package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.AgentArgError
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.ToolExecutionMode

/**
 * `render_ui`: the agent designs a page, and the chat shows it. The agent
 * writes the page itself, or, when writing a whole page of HTML is hard for
 * the model it runs on, says what the panel should show and the online model
 * writes it ([Writer]).
 */
object UiTool {

    const val NAME = "render_ui"

    /** The most a spec may be: a few sentences, and the figures or rows the page needs. */
    const val MAX_SPEC = 4000

    /** Writes the page of a panel from what it should show; throws, with a reason the agent can act on, when it cannot. */
    fun interface Writer {
        suspend fun write(title: String, spec: String): String
    }

    fun create(writer: Writer? = null): AgentTool = AgentTool(
        name = NAME,
        label = NAME,
        description = "Shows a panel you design in the chat: one page of HTML with its CSS and JavaScript inline, with a small style kit that follows the phone's theme. " +
            "Use it for what is clearer seen than read, such as a chart, a table or a small app. It loads nothing " +
            "from the network. Its buttons can send a follow-up message to you, which works only from a tap. " +
            "Give the page in html, or say what it should show in spec and the online model writes it, when one is saved. " +
            "To change a panel that is shown already, give replaces with the id it answered with. " +
            "Read the building-panels skill first.",
        parameters = AgentJson.write(
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "title" to mapOf(
                        "type" to "string",
                        "description" to "What the panel is, in a few words.",
                        "maxLength" to UiPanel.MAX_TITLE,
                    ),
                    "html" to mapOf(
                        "type" to "string",
                        "description" to "The whole page, with every style and script inline.",
                        "maxLength" to UiPanel.MAX_HTML,
                    ),
                    "spec" to mapOf(
                        "type" to "string",
                        "description" to "What the panel should show, in a few sentences with the figures or rows it needs; " +
                            "the online model writes the page from it. Give this or html.",
                        "maxLength" to MAX_SPEC,
                    ),
                    "replaces" to mapOf(
                        "type" to "string",
                        "description" to "The id of the panel this page takes the place of, as render_ui answered; that card then shows none.",
                        "maxLength" to UiPanel.MAX_ID,
                    ),
                ),
                "required" to listOf("title"),
                "additionalProperties" to false,
            ),
        ),
        executionMode = ToolExecutionMode.PARALLEL,
    ) {
        val title = args.string("title")
        val html = args.optionalString("html")?.takeIf { it.isNotBlank() }
        val spec = args.optionalString("spec")?.takeIf { it.isNotBlank() }
        if (html != null && spec != null) throw AgentArgError("Give the page in html, or a spec for the online model to write it from, not both")
        val page = html ?: spec?.let { wanted ->
            if (wanted.length > MAX_SPEC) throw AgentArgError("A spec is at most $MAX_SPEC characters")
            // A spec is written by the online model. Without one, the page is the agent's own to write.
            writer?.write(title.trim(), wanted.trim())
                ?: throw AgentArgError("A spec needs the online model, and none is saved for this app: write the page yourself in html")
        } ?: throw AgentArgError("Give the page in html, or a spec for the online model to write it from")
        // The page is not for the model to read back; it travels beside the text, for the screen.
        val panel = UiPanel.of(title, page, args.optionalString("replaces"))
        val shown = "is shown to the user in the chat (its id: $toolCallId)"
        AgentToolResult(
            listOf(
                ContentBlock.Text(
                    // The id is how the agent names this panel when it changes it later.
                    (if (panel.replaces == null) "The panel \"${panel.title}\" $shown. " else "The panel \"${panel.title}\" takes the place of the one from ${panel.replaces}, and $shown. ") +
                        "Once its page has loaded, panel_report tells how it is doing, and panel_inspect shows what it displays.",
                ),
            ),
            details = panel,
        )
    }
}
