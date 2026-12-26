package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentHttp
import com.mobiinfer.demo.agent.FakeHttp
import com.mobiinfer.demo.agent.ok
import com.mobiinfer.demo.agent.openGuard
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** `mobi.http.request`: the app makes the request, and a secret goes into it and nowhere else. */
class PluginHttpTest {

    /** Made up, with the shape of a key. */
    private val secret = "sk_" + "Qq7Ww2Ee4".repeat(4)
    private val saved = mapOf("deepseek" to secret)

    private class Asked(val http: PluginHttp, val fake: FakeHttp)

    private fun asked(respond: (okhttp3.Request) -> okhttp3.Response): Asked {
        val fake = FakeHttp(respond)
        return Asked(PluginHttp(AgentHttp(fake, openGuard())) { name ->
            saved[name] ?: throw IllegalStateException("There is no secret named \"$name\" saved in the app. The user has to save it in Settings, under Secrets for plugins, first.")
        }, fake)
    }

    private fun bodyOf(request: okhttp3.Request): String = Buffer().also { request.body!!.writeTo(it) }.readUtf8()

    @Test
    fun aSecretIsPutIntoTheHeaderAndTheAnswerIsTheServers() = runBlocking {
        val test = asked { request -> ok(request, "{\"answer\":\"fine\"}", "Content-Type" to "application/json", "X-Count" to "1", "x-count" to "2") }

        val (reply, sent) = test.http.request(
            mapOf(
                "method" to "post",
                "url" to "https://api.example.com/v1/ask",
                "headers" to mapOf("Authorization" to "Bearer \${secret:deepseek}", "X-Plain" to "1"),
                "body" to mapOf("question" to "hi"),
            ),
        )

        val request = test.fake.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://api.example.com/v1/ask", request.url.toString())
        assertEquals("Bearer $secret", request.header("Authorization"))
        assertEquals("1", request.header("X-Plain"))
        assertEquals("application/json; charset=utf-8", request.body?.contentType().toString())
        assertEquals("{\"question\":\"hi\"}", bodyOf(request))
        assertEquals(200, reply.status)
        assertEquals("{\"answer\":\"fine\"}", reply.body)
        // The names as the server wrote them; a name sent twice is joined.
        assertEquals(mapOf("Content-Type" to "application/json", "X-Count" to "1, 2"), reply.headers)
        assertFalse(reply.truncated)
        assertEquals("POST", sent.method)
        assertEquals("api.example.com", sent.host)
        assertEquals(listOf("deepseek"), sent.secretNames)
    }

    @Test
    fun textIsSentAsItIsAndNothingNeedsASecret() = runBlocking {
        val test = asked { request -> ok(request, "ok") }

        val (reply, sent) = test.http.request(
            mapOf("url" to "https://example.com/p", "method" to "PUT", "body" to "a=b", "content_type" to "text/plain", "headers" to mapOf("X-Name" to "\${secret:deepseek} and \${secret:deepseek}")),
        )

        val request = test.fake.requests.single()
        assertEquals("PUT", request.method)
        assertEquals("a=b", bodyOf(request))
        assertEquals("text/plain", request.body?.contentType().toString())
        assertEquals("$secret and $secret", request.header("X-Name"))
        assertEquals(listOf("deepseek"), sent.secretNames)
        assertEquals("ok", reply.body)
    }

    @Test
    fun whatIsRefusedBeforeAnyRequestIsMade() {
        fun refuse(request: Map<String, Any?>): String = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { asked { error("no request expected") }.http.request(request) }
        }.message!!

        assertEquals("Only https addresses are called, so that nothing travels in clear; \"http://example.com/p\" is not one", refuse(mapOf("url" to "http://example.com/p")))
        assertEquals("method is one of GET, HEAD, POST, PUT, PATCH, DELETE", refuse(mapOf("url" to "https://example.com/", "method" to "TRACE")))
        assertEquals("Give \"url\" as a string", refuse(mapOf("url" to 5)))
        assertEquals("\"url\" has to be a full address such as https://example.com/path", refuse(mapOf("url" to "example.com")))
        assertEquals(
            "A secret is referred to as \${secret:name}, with a name of lower-case letters, digits, '.', '_' or '-'",
            refuse(mapOf("url" to "https://example.com/", "headers" to mapOf("Authorization" to "Bearer \${secret:Deep Seek}"))),
        )
        assertEquals(
            "A secret is referred to as \${secret:name}, with a name of lower-case letters, digits, '.', '_' or '-'",
            refuse(mapOf("url" to "https://example.com/", "headers" to mapOf("Authorization" to "\${secret:deepseek"))),
        )
        assertEquals(
            "The name of a header is letters, digits and '-', and not one the request sets itself; \"Host\" is not a header here",
            refuse(mapOf("url" to "https://example.com/", "headers" to mapOf("Host" to "example.org"))),
        )
        assertEquals(
            "The value of header \"X-Name\" has a line break in it",
            refuse(mapOf("url" to "https://example.com/", "headers" to mapOf("X-Name" to "a\r\nb"))),
        )
        assertEquals("The value of header \"X-Name\" has to be a string", refuse(mapOf("url" to "https://example.com/", "headers" to mapOf("X-Name" to 1))))
        assertEquals("Give \"body\" as text, or as an object to send as JSON", refuse(mapOf("url" to "https://example.com/", "method" to "POST", "body" to StringBuilder("x"))))
        assertEquals("method GET carries no body", refuse(mapOf("url" to "https://example.com/", "body" to "x")))
    }

    @Test
    fun aFailureRepeatsNoValue() {
        val test = asked { throw IOException("Unexpected char 0x0a at 15 in Authorization: Bearer $secret") }

        val failure = assertThrows(IOException::class.java) {
            runBlocking {
                test.http.request(mapOf("url" to "https://example.com/", "headers" to mapOf("Authorization" to "Bearer \${secret:deepseek}")))
            }
        }

        assertEquals("The request failed: Unexpected char 0x0a at 15 in Authorization: Bearer ***", failure.message)
    }

    @Test
    fun aSecretNobodySavedIsNamedAndNothingElseIsSaid() {
        val test = asked { error("no request expected") }

        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { test.http.request(mapOf("url" to "https://example.com/", "headers" to mapOf("X-Key" to "\${secret:brave}"))) }
        }

        assertEquals(
            "There is no secret named \"brave\" saved in the app. The user has to save it in Settings, under Secrets for plugins, first.",
            failure.message,
        )
        assertTrue(test.fake.requests.isEmpty())
    }

    @Test
    fun theSecretsARequestNamesAreReadFromItsHeadersAlone() {
        val names = PluginHttp.secretNames(
            mapOf(
                "headers" to mapOf("Authorization" to "\${secret:deepseek}", "X-Other" to "\${secret:brave} \${secret:deepseek}"),
                "body" to "\${secret:never}",
                "url" to "https://example.com/?k=\${secret:never}",
            ),
        )

        assertEquals(listOf("deepseek", "brave"), names)
        assertEquals(emptyList<String>(), PluginHttp.secretNames(emptyMap()))
    }

    @Test
    fun anAnswerIsCutToWhatAPluginCanRead() = runBlocking {
        val page = "x".repeat(PluginHttp.MAX_BYTES + 10)
        val test = asked { request -> ok(request, page) }

        val (reply, _) = test.http.request(mapOf("url" to "https://example.com/big"))

        assertTrue(reply.truncated)
        assertEquals(PluginHttp.MAX_BYTES, reply.body.length)
    }
}
