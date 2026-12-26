package com.mobiinfer.demo.agent

import com.mobiinfer.demo.agent.device.SecretShapes

import okhttp3.HttpUrl
import java.io.IOException

/** Brave Search's web search endpoint. The API key stays on the phone and is never logged or echoed. */
internal class BraveSearch(private val http: AgentHttp, private val apiKey: () -> String?) {

    class Result(val title: String, val url: String, val description: String)

    class Outcome(val results: List<Result>, /** What Brave searched for when it corrected the spelling. */ val correctedQuery: String?)

    class NotConfigured : IllegalArgumentException(
        "Web search is not set up yet: the user has to add a Brave Search API key in the app's settings."
    )

    suspend fun search(query: String, count: Int = DEFAULT_COUNT, freshness: String? = null, offset: Int = 0): Outcome {
        val key = apiKey()?.trim().orEmpty()
        if (key.isEmpty()) throw NotConfigured()
        val trimmed = query.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_QUERY_LENGTH) {
            throw IllegalArgumentException("The search terms must be 1 to $MAX_QUERY_LENGTH characters")
        }
        val url = HttpUrl.Builder()
            .scheme("https")
            .host(API_HOST)
            .addPathSegments("res/v1/web/search")
            .addQueryParameter("q", trimmed)
            .addQueryParameter("count", count.coerceIn(1, MAX_COUNT).toString())
            .addQueryParameter("offset", offset.coerceIn(0, MAX_OFFSET).toString())
            // Plain descriptions: no <strong> marks around the matched words.
            .addQueryParameter("text_decorations", "0")
            .apply { if (freshness != null && freshness in FRESHNESS) addQueryParameter("freshness", freshness) }
            .build()
        val reply = http.get(
            url,
            mapOf("Accept" to "application/json", "X-Subscription-Token" to key),
            maxBytes = MAX_RESPONSE_BYTES,
        )
        if (reply.status != 200) throw IOException(describeFailure(reply.status, reply.body, key))
        return try {
            parse(String(reply.body, Charsets.UTF_8))
        } catch (e: IOException) {
            // What came back, without the key, so that the cause can be told from the message.
            throw IOException(unparseable(reply, key))
        }
    }

    private fun describeFailure(status: Int, body: ByteArray, key: String): String {
        val reason = when (status) {
            401 -> "Brave rejected the API key"
            402 -> "the Brave Search plan's limit was reached"
            422 -> "Brave rejected the request as invalid"
            429 -> "Brave is rate limiting this key; wait a second before searching again"
            else -> "Brave answered with HTTP $status"
        }
        // Whatever the body says, the key is not repeated back to the model.
        val detail = runCatching { AgentJson.parseObject(String(body, Charsets.UTF_8))["message"] as? String }
            .getOrNull()
            ?.replace(key, "***")
            ?.take(200)
        return "Web search failed: $reason" + (detail?.let { " ($it)" } ?: "")
    }

    private fun unparseable(reply: AgentHttp.Reply, key: String): String {
        val head = String(reply.body, Charsets.UTF_8).take(120).replace(key, "***").let { SecretShapes.redact(it) }
        return "Brave answered HTTP ${reply.status} with something that is not JSON" +
            (if (reply.truncated) " (its answer was larger than the limit and cut)" else "") +
            (reply.header("Content-Type")?.let { "; type $it" } ?: "") +
            (if (head.isBlank()) "; the answer was empty" else "; it starts: ${head.split(Regex("\\s+")).joinToString(" ")}")
    }

    private fun parse(json: String): Outcome {
        val root = try {
            AgentJson.parseObject(json)
        } catch (_: IllegalArgumentException) {
            throw IOException("Brave returned something that is not JSON")
        }
        val results = ((root["web"] as? Map<*, *>)?.get("results") as? List<*>).orEmpty().mapNotNull { item ->
            val entry = item as? Map<*, *> ?: return@mapNotNull null
            val link = entry["url"] as? String ?: return@mapNotNull null
            if (!link.startsWith("http://") && !link.startsWith("https://")) return@mapNotNull null
            Result(entry["title"] as? String ?: "", link, entry["description"] as? String ?: "")
        }
        val query = root["query"] as? Map<*, *>
        val corrected = (query?.get("altered") as? String)
            ?.takeIf { query["show_spelling_correction"] == true && it.isNotBlank() }
        return Outcome(results, corrected)
    }

    companion object {
        private const val API_HOST = "api.search.brave.com"
        const val DEFAULT_COUNT = 5
        private const val MAX_COUNT = 20
        private const val MAX_OFFSET = 9
        private const val MAX_QUERY_LENGTH = 400
        private const val MAX_RESPONSE_BYTES = 1024 * 1024
        private val FRESHNESS = setOf("pd", "pw", "pm", "py")
    }
}

/** Offers Brave Search to the model. */
internal class WebSearchTool(private val brave: BraveSearch) {

    val tool = AgentTool(
        name = "web_search",
        label = "Search the web",
        description = "Searches the web with Brave Search and returns titles, links and short descriptions. Read a result in full with fetch_url.",
        parameters = """{"type":"object","required":["query"],"properties":{"query":{"type":"string","description":"Search terms; short and specific works best."},"count":{"type":"integer","minimum":1,"maximum":10,"description":"How many results to return; 5 by default."},"freshness":{"type":"string","enum":["pd","pw","pm","py"],"description":"Only results from the past day (pd), week (pw), month (pm) or year (py)."},"offset":{"type":"integer","minimum":0,"maximum":9,"description":"Page of results to ask for, counting from 0."}},"additionalProperties":false}""",
        // Brave's free tier allows one search a second, so two searches never race.
        executionMode = ToolExecutionMode.SEQUENTIAL,
    ) {
        val query = args.string("query")
        val outcome = brave.search(
            query = query,
            count = args.optionalInt("count") ?: BraveSearch.DEFAULT_COUNT,
            freshness = args.optionalString("freshness"),
            offset = args.optionalInt("offset") ?: 0,
        )
        // The lines are for the model; a panel that asks gets the same results as data.
        AgentToolResult.text(
            this@WebSearchTool.format(query.trim(), outcome),
            outcome.results.map {
                mapOf("title" to it.title, "url" to it.url, "description" to it.description.replace('\n', ' ').take(MAX_DESCRIPTION_CHARS))
            },
        )
    }

    private fun format(query: String, outcome: BraveSearch.Outcome): String = buildString {
        append("Results for \"").append(outcome.correctedQuery ?: query).append('"')
        if (outcome.correctedQuery != null) append(" (spelling corrected)")
        append(":\n\n")
        if (outcome.results.isEmpty()) append("No results found.")
        outcome.results.forEachIndexed { index, result ->
            append(index + 1).append(". ").append(result.title.ifBlank { result.url }).append('\n')
            append("   ").append(result.url).append('\n')
            if (result.description.isNotBlank()) {
                append("   ").append(result.description.replace('\n', ' ').take(MAX_DESCRIPTION_CHARS)).append('\n')
            }
        }
    }.trimEnd()

    private companion object {
        const val MAX_DESCRIPTION_CHARS = 400
    }
}
