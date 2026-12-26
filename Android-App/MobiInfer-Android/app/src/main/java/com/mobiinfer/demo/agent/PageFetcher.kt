package com.mobiinfer.demo.agent

import com.mobiinfer.demo.DocumentTextExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.nio.charset.Charset
import java.nio.charset.IllegalCharsetNameException
import java.nio.charset.UnsupportedCharsetException
import java.util.Locale

internal class PageRequestFailed(val status: Int, message: String) : IOException(message)

/** The longest start of a text that still fits a small context window. */
internal object TextBudget {

    private const val LINE_BREAK_WINDOW = 400

    /**
     * The longest start of [text] that fits [maxTokens] by the app's token
     * estimate. It ends on a line break when one is close, so a page is read
     * in whole lines.
     */
    fun fit(text: String, maxTokens: Int): String {
        if (maxTokens <= 0) return ""
        if (DocumentTextExtractor.estimateTokens(text) <= maxTokens) return text
        // ASCII is the sparsest text the estimator knows, about 0.28 tokens a character.
        var low = 0
        var high = minOf(text.length, maxTokens * 4)
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (DocumentTextExtractor.estimateTokens(text.substring(0, middle)) <= maxTokens) low = middle else high = middle - 1
        }
        val lineBreak = text.lastIndexOf('\n', low - 1)
        return if (lineBreak >= low - LINE_BREAK_WINDOW && lineBreak > 0) text.substring(0, lineBreak) else text.substring(0, low)
    }
}

/** Downloads a web page or other text document and hands it out a page at a time. */
internal class PageFetcher(private val http: AgentHttp) {

    class Page(val url: String, val title: String, val text: String)

    /**
     * Follows redirects by hand; the HTTP layer checks the address of every
     * hop. An `http` address is read over `https`: the app does not make plain
     * http requests, and nearly every site answers on https.
     */
    suspend fun fetch(rawUrl: String): Page {
        var url = checked(parseUrl(rawUrl))
        var triedHttpsInstead = false
        for (hop in 0..MAX_REDIRECTS) {
            if (url.scheme == "http") {
                url = url.newBuilder().scheme("https").apply { if (url.port == 80) port(443) }.build()
                triedHttpsInstead = true
            }
            val reply = try {
                http.get(url, HEADERS)
            } catch (e: IOException) {
                if (!triedHttpsInstead) throw e
                throw IOException(
                    "${e.message ?: "No connection"}. The address was given as http://; this app only reads " +
                        "pages over https, so the https version was tried.",
                    e,
                )
            }
            val location = reply.header("Location")
            if (reply.status in 300..399 && location != null) {
                if (hop == MAX_REDIRECTS) throw IOException("More than $MAX_REDIRECTS redirects")
                val next = url.resolve(location) ?: throw IOException("Invalid redirect to \"$location\"")
                url = checked(next)
                continue
            }
            if (reply.status !in 200..299) throw PageRequestFailed(reply.status, describeStatus(reply.status))
            // Turning a large page or a PDF into text is heavy; keep it off the caller's thread.
            return withContext(Dispatchers.Default) { toPage(reply) }
        }
        throw IOException("More than $MAX_REDIRECTS redirects")
    }

    private fun parseUrl(rawUrl: String): HttpUrl =
        rawUrl.trim().toHttpUrlOrNull() ?: throw IllegalArgumentException("\"$rawUrl\" is not a valid http or https address")

    /** No user names or passwords in the address, on the first hop or any later one. */
    private fun checked(url: HttpUrl): HttpUrl {
        require(url.username.isEmpty() && url.password.isEmpty()) { "Addresses with a user name or password are not accepted" }
        return url
    }

    private fun toPage(reply: AgentHttp.Reply): Page {
        val contentType = reply.header("Content-Type")
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val url = reply.url.toString()
        val isText = mime.startsWith("text/") || mime in TEXT_TYPES || mime.endsWith("+json") || mime.endsWith("+xml")
        // Servers that say nothing, or only "bytes", get judged by what they sent.
        val unlabelled = mime.isEmpty() || mime == "application/octet-stream"
        return when {
            mime == "text/html" || mime == "application/xhtml+xml" ->
                HtmlText.extract(reply.body, url).let { Page(url, it.title, it.text) }
            mime == "application/pdf" -> document(reply, url, "pdf", mime)
            mime == WORD_DOCUMENT -> document(reply, url, "docx", mime)
            isText -> Page(url, "", decode(reply.body, charsetOf(contentType)))
            unlabelled && looksLikeText(reply.body) -> Page(url, "", decode(reply.body, charsetOf(contentType)))
            else -> throw IllegalArgumentException(
                "The address serves ${mime.ifEmpty { "binary" }} content, which cannot be read as text. " +
                    "Only web pages, PDFs, Word documents and text files can be fetched."
            )
        }
    }

    /** PDFs and Word files go through the app's own document reader. */
    private fun document(reply: AgentHttp.Reply, url: String, extension: String, mime: String): Page {
        if (reply.truncated) {
            throw IllegalArgumentException("The document is larger than ${MAX_BYTES / (1024 * 1024)} MB and was not downloaded completely")
        }
        val result = DocumentTextExtractor.extractFromBytes(reply.body, "page.$extension", mime)
        val document = when (result) {
            is DocumentTextExtractor.ExtractionResult.Success -> result.document
            is DocumentTextExtractor.ExtractionResult.Failure -> throw IllegalArgumentException(
                "Could not read the PDF (${result.detail ?: result.code.name.lowercase(Locale.ROOT).replace('_', ' ')})"
            )
        }
        return Page(url, "", document.fullText)
    }

    private fun charsetOf(contentType: String?): Charset? = contentType
        ?.lowercase(Locale.ROOT)
        ?.substringAfter("charset=", "")
        ?.substringBefore(';')
        ?.trim()
        ?.trim('"', '\'')
        ?.takeIf { it.isNotEmpty() }
        ?.let { name ->
            try {
                Charset.forName(name)
            } catch (_: IllegalCharsetNameException) {
                null
            } catch (_: UnsupportedCharsetException) {
                null
            }
        }

    private fun decode(bytes: ByteArray, charset: Charset?): String =
        String(bytes, charset ?: Charsets.UTF_8).replace("\r\n", "\n")

    private fun looksLikeText(bytes: ByteArray): Boolean = bytes.isEmpty() || bytes.asSequence().take(1024).none { it == 0.toByte() }

    val tool = AgentTool(
        name = "fetch_url",
        label = "Fetch a web page",
        description = "Downloads a web page, PDF or text file and returns its text with links in [text](url) form. " +
            "Long pages are cut to a token budget; read the rest by calling again with a larger offset.",
        parameters = """{"type":"object","required":["url"],"properties":{"url":{"type":"string","description":"The web address to read. Plain http addresses are read over https."},"max_tokens":{"type":"integer","minimum":1,"description":"How much text to return at most; the default is 2000 and the most is 6000."},"offset":{"type":"integer","minimum":0,"description":"Character position to start from; use the value given at the end of the previous result."}},"additionalProperties":false}""",
    ) {
        val page = fetch(args.string("url"))
        val start = (args.optionalInt("offset") ?: 0).coerceAtLeast(0)
        val budget = (args.optionalInt("max_tokens") ?: DEFAULT_MAX_TOKENS).coerceIn(1, MAX_TOKENS)
        val length = page.text.length
        if (start >= length) {
            return@AgentTool AgentToolResult.text(
                if (start == 0) "The page at ${page.url} has no readable text."
                else "Nothing more to read: the page has $length characters of text, all of it before offset $start.",
            )
        }
        val window = TextBudget.fit(page.text.substring(start), budget)
        // The window ends before a line break; the next one starts after it.
        var end = start + window.length
        while (end < length && page.text[end] == '\n') end++
        AgentToolResult.text(
            pageHeader(page) +
                (if (start > 0) "Continuing at character $start of $length.\n\n" else "") +
                // Page text is data; it must not be able to close its own wrapper.
                window.replace("</web_page>", "</ web_page>") + "\n" +
                (if (end < length) "\n[The text continues at character $end of $length. Call fetch_url again with offset=$end to read on.]\n" else "") +
                "</web_page>",
        )
    }

    private fun pageHeader(page: Page): String =
        "<web_page url=\"" + page.url + "\">\n" +
            (if (page.title.isNotEmpty()) "Title: " + page.title + "\n" else "") +
            "\n"

    companion object {
        const val MAX_BYTES = AgentHttp.DEFAULT_MAX_BYTES
        private const val MAX_REDIRECTS = 5
        const val DEFAULT_MAX_TOKENS = 2000
        const val MAX_TOKENS = 6000
        private const val WORD_DOCUMENT = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        private val HEADERS = mapOf(
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.5",
            "Accept-Language" to Locale.getDefault().toLanguageTag(),
        )
        private val TEXT_TYPES = setOf(
            "application/json",
            "application/xml",
            "application/javascript",
            "application/x-yaml",
            "application/rss+xml",
        )

        internal fun describeStatus(status: Int): String = when (status) {
            401, 403 -> "The site refused the request (HTTP $status); it may only answer browsers"
            404, 410 -> "The page is not there any more (HTTP $status)"
            429 -> "The site is rate limiting this device (HTTP 429); wait before trying again"
            in 500..599 -> "The site failed to respond (HTTP $status)"
            else -> "The site answered with HTTP $status"
        }
    }
}
