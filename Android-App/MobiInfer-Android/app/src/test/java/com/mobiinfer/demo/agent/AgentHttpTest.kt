package com.mobiinfer.demo.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AgentHttpTest {

    private val url = "https://example.com/page".toHttpUrl()

    @Test
    fun aReplyCarriesStatusHeadersAndBody() = runBlocking {
        val fake = FakeHttp { request -> status(request, 202, "hello", "Content-Type" to "text/plain") }

        val reply = AgentHttp(fake, openGuard()).get(url, mapOf("Accept" to "text/html"))

        assertEquals(202, reply.status)
        assertEquals("hello", String(reply.body))
        assertEquals("text/plain", reply.header("Content-Type"))
        assertEquals(url, reply.url)
        assertFalse(reply.truncated)
        val request = fake.requests.single()
        assertEquals("GET", request.method)
        assertEquals("text/html", request.header("Accept"))
        assertTrue(request.header("User-Agent")!!.startsWith("MobiInfer-Agent/"))
    }

    @Test
    fun aBodyOverTheLimitIsCutAndReported() = runBlocking {
        val big = AgentHttp(FakeHttp { ok(it, "x".repeat(50_000)) }, openGuard())

        val reply = big.get(url, maxBytes = 10_000)
        assertEquals(10_000, reply.body.size)
        assertTrue(reply.truncated)

        // Exactly at the limit the body is whole; one byte more is a cut.
        assertFalse(AgentHttp(FakeHttp { ok(it, "y".repeat(10_000)) }, openGuard()).get(url, maxBytes = 10_000).truncated)
        val barely = AgentHttp(FakeHttp { ok(it, "z".repeat(10_001)) }, openGuard()).get(url, maxBytes = 10_000)
        assertTrue(barely.truncated)
        assertEquals(10_000, barely.body.size)
    }

    @Test
    fun aFailedConnectionSurfacesAsTheException() {
        val http = AgentHttp(FakeHttp { throw IOException("connection reset") }, openGuard())

        assertEquals("connection reset", assertThrows(IOException::class.java) { runBlocking { http.get(url) } }.message)
    }

    @Test
    fun aPostCarriesItsBodyAndHeaders() = runBlocking {
        val fake = FakeHttp { ok(it, "{}") }

        AgentHttp(fake, openGuard()).post(url, "application/json", """{"a":1}""", mapOf("X-Subscription-Token" to "secret"))

        val request = fake.requests.single()
        val sent = Buffer()
        val body = request.body!!
        body.writeTo(sent)
        assertEquals("""{"a":1}""", sent.readUtf8())
        assertEquals("application/json; charset=utf-8", body.contentType().toString())
        assertEquals("secret", request.header("X-Subscription-Token"))
    }

    @Test
    fun cancellingTheCallClosesTheConnection() = runBlocking {
        val fake = FakeHttp { throw IOException("unreachable") }.apply { hang = true }

        val job = launch(Dispatchers.Default) { AgentHttp(fake, openGuard()).get(url) }
        withTimeout(5_000) { while (fake.requests.isEmpty()) delay(10) }
        job.cancelAndJoin()

        assertTrue(fake.cancelled.get())
    }

    @Test
    fun noRequestLeavesWithoutItsAddressChecked() = runBlocking<Unit> {
        val private = AddressGuard({ listOf(java.net.InetAddress.getByName("10.0.0.5")) }) { emptyList() }
        val fake = FakeHttp { throw AssertionError("the request was sent") }
        val http = AgentHttp(fake, private)

        val error = assertThrows(AddressGuard.Refused::class.java) { runBlocking { http.get("https://example.com/".toHttpUrl()) } }
        assertEquals("Refused: example.com (10.0.0.5) is not a public internet address", error.message)
        assertThrows(AddressGuard.Refused::class.java) { runBlocking { http.get("http://127.0.0.1:8080/".toHttpUrl()) } }
        assertThrows(AddressGuard.Refused::class.java) { runBlocking { http.post("https://example.com/".toHttpUrl(), "text/plain", "x") } }
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun theRealClientRefusesALoopbackAddressBeforeConnecting() {
        // OkHttp connects to a literal address without asking the DNS hook, so
        // the check in AgentHttp is what stands between a tool and port 9 here.
        val error = assertThrows(AddressGuard.Refused::class.java) {
            runBlocking { AgentHttp.create(AddressGuard()).get("http://127.0.0.1:9/".toHttpUrl()) }
        }

        assertEquals("Refused: 127.0.0.1 is not a public internet address", error.message)
    }
}
