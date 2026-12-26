package com.mobiinfer.demo.agent

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor
import java.io.ByteArrayInputStream

/** Turns a web page into the plain text and links an agent can read. */
internal object HtmlText {

    class Page(val title: String, val text: String)

    private const val REMOVED =
        "script, style, noscript, template, svg, canvas, iframe, object, embed, link, meta, " +
            "nav, footer, form, button, input, select, textarea, [hidden], [aria-hidden=true]"
    private val HEADINGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    private val CELLS = setOf("td", "th")
    private val WHITESPACE = Regex("\\s+")
    private const val DEFAULT_MAX_CHARS = 400_000

    /**
     * Extracts the readable text of a page. The title is reported separately
     * and links become `[text](url)` resolved against [baseUrl]. Everything
     * after [maxChars] is dropped.
     */
    fun extract(html: ByteArray, baseUrl: String?, maxChars: Int = DEFAULT_MAX_CHARS): Page {
        // A null charset lets Jsoup take it from the BOM or a <meta charset> tag.
        val document = Jsoup.parse(ByteArrayInputStream(html), null, baseUrl ?: "")
        val title = document.title().trim()
        document.getElementsByTag("head").remove()
        val body = document.body() ?: return Page(title, "")
        body.select(REMOVED).remove()
        val writer = Writer(maxChars)
        NodeTraversor.traverse(writer, mainContent(body))
        return Page(title, tidy(writer.out.toString()))
    }

    /** `<main>`, `<article>` or `role=main` when it holds most of the page; the body otherwise. */
    private fun mainContent(body: Element): Element {
        val total = body.text().length
        val candidate = body.select("main, article, [role=main]").maxByOrNull { it.text().length } ?: return body
        return if (candidate.text().length * 4 >= total) candidate else body
    }

    /**
     * One block per line, no trailing spaces, no empty lines. A table row
     * loses the separator in front of its first cell; indentation elsewhere is
     * kept, because inside `<pre>` it is part of the text.
     */
    private fun tidy(text: String): String = text.lineSequence()
        .map { it.trimEnd() }
        .map { if (it.trimStart().startsWith('|')) it.trimStart().trimStart('|').trimStart() else it }
        .filter { it.isNotEmpty() && it != "|" }
        .joinToString("\n")
        .trim()

    /** Walks the document and writes text, with a line break for every block element. */
    private class Writer(private val maxChars: Int) : NodeVisitor {
        val out = StringBuilder()
        private var preDepth = 0
        private val links = ArrayList<PendingLink>()

        private class PendingLink(val element: Element, val at: Int, val url: String)

        override fun head(node: Node, depth: Int) {
            when (node) {
                is TextNode -> {
                    val text = if (preDepth > 0) node.wholeText else spaced(node.text())
                    // Indentation in the HTML source is not text; inside <pre> it is.
                    append(if (preDepth == 0 && (out.isEmpty() || out.endsWith('\n'))) text.trimStart() else text)
                }
                is Element -> when (val name = node.normalName()) {
                    "pre" -> {
                        newline(1)
                        preDepth++
                    }
                    "br" -> newline(1)
                    in HEADINGS -> {
                        newline(1)
                        append("#".repeat(name[1] - '0') + " ")
                    }
                    "li" -> {
                        newline(1)
                        append("- ")
                    }
                    "dt" -> newline(1)
                    "dd" -> {
                        newline(1)
                        append("    ")
                    }
                    in CELLS -> append(" | ")
                    "img" -> node.attr("alt").trim().takeIf { it.isNotEmpty() }?.let { append("[Image: $it]") }
                    "a" -> {
                        val href = node.attr("href").trim()
                        val url = node.absUrl("href")
                        // Anchors, mailto and javascript links are left as their text.
                        if (!href.startsWith("#") && (url.startsWith("http://") || url.startsWith("https://"))) {
                            links += PendingLink(node, out.length, url)
                        }
                    }
                    else -> if (node.isBlock) newline(1)
                }
            }
        }

        override fun tail(node: Node, depth: Int) {
            if (node !is Element) return
            // Jsoup counts table cells as block elements; a row stays on one line.
            when (node.normalName()) {
                "pre" -> {
                    preDepth = maxOf(0, preDepth - 1)
                    newline(1)
                }
                "a" -> closeLink(node)
                in HEADINGS, in CELLS -> Unit
                else -> if (node.isBlock) newline(1)
            }
        }

        /** Rewrites the link's text as `[text](url)`; a link without text becomes its URL. */
        private fun closeLink(element: Element) {
            val pending = links.lastOrNull()?.takeIf { it.element === element } ?: return
            links.removeAt(links.size - 1)
            val label = WHITESPACE.replace(out.substring(pending.at).replace('\u00A0', ' '), " ").trim()
            out.setLength(pending.at)
            when {
                label.isEmpty() -> append(pending.url)
                label == pending.url -> append(label)
                else -> {
                    out.append('[').append(label).append("](").append(pending.url).append(')')
                    if (out.length > maxChars) out.setLength(maxChars)
                }
            }
        }

        private fun append(text: String) {
            if (text.isEmpty() || out.length >= maxChars) return
            out.append(if (text.length > maxChars - out.length) text.substring(0, maxChars - out.length) else text)
        }

        /** Ends the current line so that at least [count] line breaks precede what comes next. */
        private fun newline(count: Int) {
            while (out.endsWith(' ')) out.setLength(out.length - 1)
            var present = 0
            while (present < count && present < out.length && out[out.length - 1 - present] == '\n') present++
            repeat(count - present) { append("\n") }
        }

        private fun spaced(text: String): String = text.replace('\u00A0', ' ').let {
            if (it.any(Char::isWhitespace)) WHITESPACE.replace(it, " ") else it
        }
    }
}
