package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.AgentLlmClient
import com.mobiinfer.demo.agent.AgentLlmRequest
import com.mobiinfer.demo.agent.AgentMessage
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.StopReason
import com.mobiinfer.demo.agent.extend.BuiltinSkills
import kotlinx.coroutines.CancellationException

/**
 * A page for `render_ui`, written from a spec by the online model. Asked for a
 * whole page of HTML, the phone's own model now and then gets it wrong; a few
 * sentences of what to show are easier for it to write, and the online model
 * is good at the page. So the agent on the phone says what the panel should
 * show, and this asks the online model to write it, with the building-panels
 * skill as its guide.
 *
 * The spec leaves the phone. That is the online model's capability, which the
 * caller asks for first; this only writes.
 */
class PanelWriter(private val llm: AgentLlmClient, private val guide: String = BuiltinSkills.BUILDING_PANELS.body) {

    /**
     * The page for the panel [title], showing what [spec] says. Throws with a
     * reason the agent can act on (write the page itself) when none was written.
     */
    suspend fun write(title: String, spec: String): String {
        val reply = try {
            llm.stream(
                AgentLlmRequest(
                    systemPrompt = GUIDE.replace("{guide}", guide),
                    messages = listOf(AgentMessage.User(listOf(ContentBlock.Text("Title: $title\n\nThe panel should show:\n$spec")))),
                    tools = emptyList(),
                ),
            ) { _, _ -> }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException("The online model could not be reached to write the page: ${e.message?.take(160)?.ifBlank { null } ?: e.javaClass.simpleName}.")
        }
        if (reply.stopReason == StopReason.ERROR) {
            throw IllegalStateException("The online model could not write the page" + (reply.errorMessage?.take(200)?.let { ": $it" } ?: "") + ".")
        }
        return page(reply.text) ?: throw IllegalStateException(NOT_A_PAGE)
    }

    companion object {
        const val NOT_A_PAGE = "The online model wrote nothing that is a page of HTML. Write the page yourself in html."

        private val FENCE = Regex("```[a-zA-Z]*\\s*\\n?([\\s\\S]*?)```")
        private val PAGE_START = Regex(
            "^(<!doctype|<html|<head|<body|<style|<script|<meta|<title|<div|<main|<section|<article|<header|<footer|<h[1-6]|<p|<span|<canvas|<svg|<table|<ul|<form|<button|<input)",
            RegexOption.IGNORE_CASE,
        )
        private val TAG = Regex("</?[a-zA-Z][^>]*>")

        private val GUIDE = "You write one page of HTML for a panel in an Android chat app, from a short spec. " +
            "Return the page alone: no markdown fence, and nothing before or after it. It loads nothing from the network; every style and script is inline. " +
            "Use the style kit's classes where they fit (card, row, col, btn, big, muted, good, bad, num, bar, grid) and write as little CSS of your own as you can. " +
            "Keep it to the size of a card: one idea, large type, little chrome. Put the figures of the spec in the page as they are. " +
            "Where the spec asks for something live, use the mobi bridge as the guide says. The guide:\n\n{guide}"

        /** The page in what the model wrote: a fenced one is unwrapped and one wrapped in prose is found; null when there is none, or too much. */
        fun page(written: String): String? {
            val text = written.trim()
            val page = (FENCE.find(text)?.groupValues?.get(1) ?: text).trim()
            if (page.isEmpty() || page.length > UiPanel.MAX_HTML) return null
            // The page runs from its first tag to its last; words around it are not kept.
            val start = page.indexOf('<')
            val fromFirst = page.substring(start.coerceAtLeast(0))
            val markup = if (start >= 0 && PAGE_START.containsMatchIn(fromFirst.take(60))) fromFirst.substring(0, fromFirst.lastIndexOf('>') + 1) else page
            return markup.takeIf { TAG.containsMatchIn(it) }
        }
    }
}
