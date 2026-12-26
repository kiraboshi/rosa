package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentHttp
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.device.SecretShapes
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException

/**
 * `mobi.http.request` as the app performs it for a plugin. The script names a
 * method, an address, headers and a body; in a header's value it may refer to
 * a secret as `${secret:name}`, which the app fills in through [secret].
 *
 * So a value crosses from the store into the request and nowhere else: not
 * into the script, which never sees the headers as they were sent; not into a
 * message, since every failure is repeated with the values taken out; and not
 * into any log. Only https addresses are called, so it is not sent in clear.
 */
internal class PluginHttp(
    private val http: AgentHttp,
    /** The value of a secret, by name; throws when the plugin was not granted it or none is saved. */
    private val secret: (String) -> String,
) {

    class Reply(val status: Int, val headers: Map<String, String>, val body: String, val truncated: Boolean)

    /** What a request was, for the audit: never a value. */
    class Sent(val method: String, val host: String, val secretNames: List<String>)

    suspend fun request(request: Map<String, Any?>): Pair<Reply, Sent> {
        val method = ((request["method"] as? String) ?: "GET").trim().uppercase()
        require(method in METHODS) { "method is one of ${METHODS.joinToString(", ")}" }
        require(method !in BODILESS || request["body"] == null) { "method $method carries no body" }
        val address = request["url"] as? String ?: throw IllegalArgumentException("Give \"url\" as a string")
        val url = try {
            address.toHttpUrl()
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("\"url\" has to be a full address such as https://example.com/path")
        }
        require(url.isHttps) { "Only https addresses are called, so that nothing travels in clear; \"$address\" is not one" }

        val values = ArrayList<String>()
        val names = ArrayList<String>()
        val headers = LinkedHashMap<String, String>()
        for ((given, raw) in (request["headers"] as? Map<*, *>).orEmpty()) {
            val name = given.toString()
            require(HEADER_NAME.matches(name) && name.lowercase() !in RESERVED_HEADERS) {
                "The name of a header is letters, digits and '-', and not one the request sets itself; \"$name\" is not a header here"
            }
            val value = raw as? String ?: throw IllegalArgumentException("The value of header \"$name\" has to be a string")
            require(value.none { it == '\r' || it == '\n' }) { "The value of header \"$name\" has a line break in it" }
            // Every reference well-formed, or none is filled in: a half-written one would go out as it stands.
            val references = REFERENCE.findAll(value).toList()
            require(references.size == occurrences(value, REFERENCE_TEXT)) { malformed() }
            for (found in references) names += found.groupValues[1]
            headers[name] = REFERENCE.replace(value) { found -> secret(found.groupValues[1]).also { values += it } }
        }

        val body = request["body"]?.let { text(it) }
        val contentType = (request["content_type"] as? String) ?: if (body == null) null else JSON
        val reply = try {
            http.exchange(method, url, headers, contentType, body?.toByteArray(Charsets.UTF_8), MAX_BYTES)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException("The request failed: " + hide(e.message ?: e.javaClass.simpleName, values))
        }
        val shown = reply.headers.names().associate { name -> name to reply.headers.values(name).joinToString(", ") }
        return Reply(reply.status, shown, String(reply.body, Charsets.UTF_8), reply.truncated) to
            Sent(method, url.host, names.distinct())
    }

    /** A body as the script gave it: text as it is, anything else as JSON. */
    private fun text(value: Any?): String = when (value) {
        is String -> value
        is Map<*, *>, is List<*>, is Number, is Boolean -> AgentJson.write(value)
        else -> throw IllegalArgumentException("Give \"body\" as text, or as an object to send as JSON")
    }

    private fun malformed(): String = "A secret is referred to as \${secret:name}, with a name of lower-case letters, digits, '.', '_' or '-'"

    /** How often [part] is in [text], one after another. */
    private fun occurrences(text: String, part: String): Int {
        var at = text.indexOf(part)
        var times = 0
        while (at >= 0) {
            times++
            at = text.indexOf(part, at + part.length)
        }
        return times
    }

    /** [text] with every [values] and anything key-shaped taken out. */
    private fun hide(text: String, values: List<String>): String {
        var hidden = text
        for (value in values.filter { it.length >= 4 }.distinct().sortedByDescending { it.length }) hidden = hidden.replace(value, "***")
        return SecretShapes.redact(hidden)
    }

    companion object {
        /** The secrets a request's headers refer to, by name: all the bridge needs to check the plugin's grant. */
        fun secretNames(request: Map<String, Any?>): List<String> =
            ((request["headers"] as? Map<*, *>).orEmpty()).values.filterIsInstance<String>()
                .flatMap { REFERENCE.findAll(it).map { found -> found.groupValues[1] } }.distinct()

        val METHODS = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")
        val BODILESS = setOf("GET", "HEAD")
        val RESERVED_HEADERS = setOf("host", "content-length", "connection", "transfer-encoding")
        val HEADER_NAME = Regex("^[A-Za-z0-9-]{1,64}$")
        val REFERENCE_TEXT = "\${secret:"
        // Both braces are escaped: the phone's regex engine refuses a bare one, where Java takes it for a character.
        val REFERENCE = Regex("\\$\\{secret:([a-z0-9][a-z0-9_.-]{0,47})\\}")
        const val JSON = "application/json; charset=utf-8"
        const val MAX_BYTES = 512 * 1024
    }
}
