package com.mobiinfer.demo.control

import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** The listener with real sockets on the phone's own address, as the image API's is tried. */
class ControlServerTest {

    private class Recording : ControlBackend {
        val calls = CopyOnWriteArrayList<ControlRequest>()
        var reply: (ControlRequest) -> Reply = { Reply.Json(200, """{"ok":true}""") }
        var onStream: suspend (ControlRequest, suspend (String) -> Unit) -> Unit = { _, write -> write(eventLine("hello", "{}")) }

        override suspend fun handle(request: ControlRequest): Reply {
            calls += request
            return reply(request)
        }

        override suspend fun stream(request: ControlRequest, write: suspend (text: String) -> Unit) {
            calls += request
            onStream(request, write)
        }
    }

    private class Http(val status: Int, val head: String, val body: String)

    private val token = ControlToken.generate()
    private val backend = Recording()
    private val events = CopyOnWriteArrayList<Pair<String, String>>()
    private val made = ArrayList<ControlServer>()

    @After
    fun stop() {
        made.forEach { runCatching { it.close() } }
    }

    private fun server(
        token: () -> String? = { this.token },
        pauseAfter: Int = 20,
        wait: (Long) -> Unit = {},
    ): ControlServer = ControlServer(
        bindHost = "127.0.0.1",
        requestedPort = 0,
        token = token,
        backend = backend,
        onEvent = { event, detail -> events += event to detail },
        deniedDelayMs = 0L,
        wait = wait,
        readTimeoutMs = 5_000L,
        pauseAfter = pauseAfter,
    ).also { server ->
        server.start()
        made += server
    }

    /** One request written whole, then everything that comes back until the listener closes the connection; null when nothing did. */
    private fun send(port: Int, request: String): Http? {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            socket.soTimeout = 8_000
            socket.getOutputStream().write(request.toByteArray(StandardCharsets.ISO_8859_1))
            socket.getOutputStream().flush()
            val bytes = try {
                socket.getInputStream().readBytes()
            } catch (e: SocketTimeoutException) {
                return null
            } catch (e: IOException) {
                return null
            }
            if (bytes.isEmpty()) return null
            val text = bytes.toString(StandardCharsets.ISO_8859_1)
            val split = text.indexOf("\r\n\r\n")
            val head = if (split < 0) text else text.substring(0, split)
            val body = if (split < 0) "" else text.substring(split + 4)
            val status = head.lineSequence().first().split(' ').getOrNull(1)?.toIntOrNull()
            return Http(status ?: 0, head, body)
        }
    }

    private fun request(method: String, target: String, port: Int, authorization: String? = "Bearer $token", host: String? = "127.0.0.1:$port", origin: String? = null, body: String? = null, extra: String = ""): String = buildString {
        append(method).append(' ').append(target).append(" HTTP/1.1\r\n")
        if (host != null) append("Host: ").append(host).append("\r\n")
        if (authorization != null) append("Authorization: ").append(authorization).append("\r\n")
        if (origin != null) append("Origin: ").append(origin).append("\r\n")
        if (extra.isNotEmpty()) append(extra)
        if (body != null) {
            append("Content-Type: application/json\r\n")
            append("Content-Length: ").append(body.toByteArray(StandardCharsets.UTF_8).size).append("\r\n")
        }
        append("\r\n")
        if (body != null) append(body)
    }

    @Test
    fun nothingIsAnsweredWithoutTheToken() {
        val server = server()
        val port = server.boundPort
        val known = send(port, request("GET", "/v1/state", port, authorization = null))
        val unknown = send(port, request("GET", "/v1/nowhere", port, authorization = null))
        assertNotNull(known)
        assertEquals(401, known!!.status)
        assertEquals("""{"error":{"code":"unauthorized","message":"A bearer token made by this app is needed."}}""", known.body)
        // A caller without the token cannot even tell which routes exist.
        assertEquals(known.body, unknown!!.body)
        assertTrue(backend.calls.isEmpty())
        assertEquals(0L, server.handled.get())
    }

    @Test
    fun aWrongTokenIsRefusedAndCounted() {
        val server = server()
        val reply = send(server.boundPort, request("GET", "/v1/state", server.boundPort, authorization = "Bearer ${ControlToken.generate()}"))
        assertEquals(401, reply!!.status)
        assertEquals(1L, server.refused.get())
        assertEquals(1, server.wrongTokensLately)
        assertEquals(listOf("denied" to "GET /v1/state"), events.filter { it.first != "started" })
        assertTrue(backend.calls.isEmpty())
    }

    @Test
    fun aTokenThatIsNotTheListenersOwnRefusesEverything() {
        val server = server(token = { "not a token" })
        val reply = send(server.boundPort, request("GET", "/v1/state", server.boundPort))
        assertEquals(401, reply!!.status)
        val none = server(token = { null })
        assertEquals(401, send(none.boundPort, request("GET", "/v1/state", none.boundPort))!!.status)
    }

    @Test
    fun theRightTokenReachesTheBackendAndTheAnswerClosesTheConnection() {
        val server = server()
        val reply = send(server.boundPort, request("GET", "/v1/state", server.boundPort))!!
        assertEquals(200, reply.status)
        assertEquals("""{"ok":true}""", reply.body)
        assertTrue(reply.head, reply.head.contains("Content-Type: application/json; charset=utf-8"))
        assertTrue(reply.head, reply.head.contains("Cache-Control: no-store"))
        assertTrue(reply.head, reply.head.contains("Connection: close"))
        // No page in a browser is a caller.
        assertFalse(reply.head.contains("Access-Control", ignoreCase = true))
        assertEquals(1L, server.handled.get())
        assertEquals("GET", backend.calls.single().method)
        assertEquals("/v1/state", backend.calls.single().path)
    }

    @Test
    fun theBodyAndTheQueryReachTheBackend() {
        val server = server()
        val port = server.boundPort
        send(port, request("POST", "/v1/agent/call?q=hello%20there&n=3", port, body = """{"tool":"x","args":{"a":1}}"""))
        val call = backend.calls.single()
        assertEquals("hello there", call.query["q"])
        assertEquals("3", call.query["n"])
        assertEquals("""{"tool":"x","args":{"a":1}}""", call.text)
    }

    @Test
    fun aRequestFromAnotherAddressIsRefused() {
        val server = server()
        val port = server.boundPort
        assertEquals("host_refused", code(send(port, request("GET", "/v1/state", port, host = "evil.example:8765"))!!))
        assertEquals("host_required", code(send(port, request("GET", "/v1/state", port, host = null))!!))
        assertEquals("origin_refused", code(send(port, request("GET", "/v1/state", port, origin = "https://evil.example"))!!))
        assertEquals(403, send(port, request("GET", "/v1/state", port, host = "evil.example"))!!.status)
        // Through `adb forward` the port in the host is the caller's own.
        assertEquals(200, send(port, request("GET", "/v1/state", port, host = "localhost:18765"))!!.status)
        assertEquals(200, send(port, request("GET", "/v1/state", port, host = "127.0.0.1"))!!.status)
        assertTrue(backend.calls.all { it.path == "/v1/state" })
        assertEquals(2, backend.calls.size)
    }

    @Test
    fun aRefusalFromTheAppIsAnsweredAsItSays() {
        val server = server()
        backend.reply = { throw Fault(409, "busy", "A run is going.", mapOf("field" to "engine")) }
        val reply = send(server.boundPort, request("POST", "/v1/engine/unload", server.boundPort, body = "{}"))!!
        assertEquals(409, reply.status)
        assertEquals("""{"error":{"code":"busy","message":"A run is going.","field":"engine"}}""", reply.body)
    }

    @Test
    fun aFaultInTheAppIsNotToldWhole() {
        val server = server()
        backend.reply = { throw IllegalStateException("could not read /data/user/0/com.mobiinfer.demo.fork/files/secret") }
        val reply = send(server.boundPort, request("GET", "/v1/state", server.boundPort))!!
        assertEquals(500, reply.status)
        assertEquals("""{"error":{"code":"internal","message":"The request could not be answered."}}""", reply.body)
        // The audit keeps the kind of what went wrong.
        assertTrue(events.any { it.first == "request_failed" && it.second.contains("IllegalStateException") })
    }

    @Test
    fun afterEnoughWrongTokensTheyGoUnansweredWhileTheRightOneStillWorks() {
        var waits = 0L
        val server = server(pauseAfter = 3, wait = { waits++ })
        val port = server.boundPort
        val wrong = "Bearer ${ControlToken.generate()}"
        assertEquals(401, send(port, request("GET", "/v1/state", port, wrong))!!.status)
        assertEquals(401, send(port, request("GET", "/v1/state", port, wrong))!!.status)
        assertEquals(2L, waits)
        // The third is not answered at all, and not made to wait either.
        assertNull(send(port, request("GET", "/v1/state", port, wrong)))
        assertEquals(2L, waits)
        assertEquals(3L, server.refused.get())
        // Whoever holds the token is not locked out by it.
        assertEquals(200, send(port, request("GET", "/v1/state", port))!!.status)
        assertEquals(0, server.wrongTokensLately)
    }

    @Test
    fun aBodyOverTheLimitIsRefusedBeforeItIsRead() {
        val server = server()
        val reply = send(server.boundPort, request("GET", "/v1/state", server.boundPort, extra = "Content-Length: 300000\r\n"))!!
        assertEquals(413, reply.status)
        assertTrue(reply.body.contains("\"too_large\""))
    }

    @Test
    fun aMalformedRequestIsRefused() {
        val server = server()
        val reply = send(server.boundPort, "NOT A REQUEST\r\n\r\n")!!
        assertEquals(400, reply.status)
    }

    @Test
    fun aStreamIsWrittenAsEvents() {
        val server = server()
        backend.reply = { request -> if (request.path == "/v1/events") Reply.Stream else Reply.Json(200, "{}") }
        val reply = send(server.boundPort, request("GET", "/v1/events", server.boundPort))!!
        assertEquals(200, reply.status)
        assertTrue(reply.head, reply.head.contains("Content-Type: text/event-stream; charset=utf-8"))
        assertFalse(reply.head.contains("Content-Length"))
        assertEquals("event: hello\ndata: {}\n\n", reply.body)
    }

    @Test
    fun stoppingTheListenerEndsAStream() {
        val server = server()
        backend.reply = { Reply.Stream }
        val streaming = AtomicBoolean(false)
        backend.onStream = { _, write ->
            streaming.set(true)
            try {
                while (true) {
                    write(eventLine("", ""))
                    delay(50)
                }
            } finally {
                streaming.set(false)
            }
        }
        val read = AtomicLong(0)
        val finished = AtomicBoolean(false)
        val reader = Thread {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", server.boundPort), 2_000)
                    socket.soTimeout = 8_000
                    socket.getOutputStream().write(request("GET", "/v1/events", server.boundPort).toByteArray(StandardCharsets.ISO_8859_1))
                    socket.getOutputStream().flush()
                    val buffer = ByteArray(4096)
                    while (socket.getInputStream().read(buffer) >= 0) read.addAndGet(1)
                }
            } catch (_: IOException) {
            } finally {
                finished.set(true)
            }
        }
        reader.start()
        val deadline = System.currentTimeMillis() + 5_000
        while (!streaming.get() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(streaming.get())
        assertEquals(1, server.streaming.get())
        server.close()
        reader.join(8_000)
        assertFalse("the reader was still connected after the listener stopped", reader.isAlive)
        assertTrue(finished.get())
        assertTrue(read.get() > 0)
    }

    @Test
    fun aListenerOnATakenPortSaysSoAndDoesNotPretendToListen() {
        val first = server()
        val second = ControlServer("127.0.0.1", first.boundPort, { token }, backend)
        var failed: IOException? = null
        try {
            second.start()
        } catch (e: IOException) {
            failed = e
        }
        assertNotNull(failed)
        assertFalse(second.isRunning)
    }

    @Test
    fun startingTwiceIsOnce() {
        val server = server()
        assertEquals(server.boundPort, server.start())
    }

    @Test
    fun aFifthStreamIsRefusedWhileFourAreWritten() {
        val server = server()
        backend.reply = { Reply.Stream }
        val gate = CountDownLatch(1)
        backend.onStream = { _, write ->
            write(eventLine("", ""))
            gate.await()
        }
        val port = server.boundPort
        val readers = (1..4).map {
            Thread { send(port, request("GET", "/v1/events", port)) }.apply { isDaemon = true; start() }
        }
        try {
            val deadline = System.currentTimeMillis() + 5_000
            while (server.streaming.get() < 4 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(4, server.streaming.get())
            val fifth = send(port, request("GET", "/v1/events", port))!!
            assertEquals(429, fifth.status)
            assertEquals("""{"error":{"code":"too_many_streams","message":"At most 4 streams are written at once."}}""", fifth.body)
            // A request is still answered while the streams are written.
            assertEquals(401, send(port, request("GET", "/v1/state", port, authorization = null))!!.status)
        } finally {
            gate.countDown()
            readers.forEach { it.join(8_000) }
        }
    }

    private fun code(reply: Http): String? = Regex(""""code":"([a-z_]+)"""").find(reply.body)?.groupValues?.get(1)
}
