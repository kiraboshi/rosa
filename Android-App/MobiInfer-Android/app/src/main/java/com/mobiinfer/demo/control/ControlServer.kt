package com.mobiinfer.demo.control

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.ImageLocalApiServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/** One request from a caller. The token was checked before any of this reaches the app. */
internal class ControlRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    val text: String get() = body.toString(StandardCharsets.UTF_8)
}

/** Why a request was not answered as asked: the status to give, and a code a caller can branch on. */
internal class Fault(
    val status: Int,
    val code: String,
    override val message: String,
    val extra: Map<String, Any?> = emptyMap(),
) : RuntimeException(message)

internal sealed class Reply {
    class Json(val status: Int, val body: String) : Reply()
    class Bytes(val status: Int, val type: String, val body: ByteArray) : Reply()

    /** A stream of events, which [ControlBackend.stream] writes until the caller goes away. */
    data object Stream : Reply()
}

/** What answers the requests that carried the right token. */
internal interface ControlBackend {
    suspend fun handle(request: ControlRequest): Reply

    /** Writes one live stream for a request that asks for one; it ends when the caller goes away or the listener stops. */
    suspend fun stream(request: ControlRequest, write: suspend (text: String) -> Unit)
}

internal fun faultBody(fault: Fault): String =
    AgentJson.write(mapOf("error" to (mapOf("code" to fault.code, "message" to fault.message) + fault.extra)))

internal fun faultReply(status: Int, code: String, message: String): Reply.Json =
    Reply.Json(status, faultBody(Fault(status, code, message)))

/** One server-sent event; an empty [name] is the comment that keeps a connection from being closed for idleness. */
internal fun eventLine(name: String, data: String): String =
    if (name.isEmpty()) ": ping\n\n" else "event: $name\ndata: $data\n\n"

/**
 * How many wrong tokens have been shown lately, and whether that is enough to
 * stop answering them at all for a while. The right token is never affected:
 * whoever hammers the endpoint cannot lock its owner out with it.
 */
internal class DenialWindow(private val pauseAfter: Int, private val windowMs: Long) {
    private val at = ArrayDeque<Long>()

    val count: Int
        @Synchronized get() = at.size

    /** Notes a wrong token shown at [now]; true when wrong ones should now go unanswered. */
    @Synchronized
    fun denied(now: Long): Boolean {
        while (at.isNotEmpty() && now - at.first() > windowMs) at.removeFirst()
        at.addLast(now)
        return at.size >= pauseAfter
    }

    @Synchronized
    fun passed() = at.clear()
}

/**
 * Why a request did not come to this phone's own address, or null when it
 * did. A page in a browser that resolves its own name to 127.0.0.1 sends its
 * name as the host, and a browser always says where it is from; a caller on
 * the phone, or one through `adb forward`, sends a loopback name and no origin.
 * The port is not compared, since with `adb forward` it is the caller's own.
 */
internal fun controlHostProblem(host: String?, origin: String?): String? {
    if (!origin.isNullOrBlank()) return "origin_refused"
    if (host.isNullOrBlank()) return "host_required"
    val name = host.trim().lowercase(Locale.ROOT)
    val bare = when {
        name.startsWith("[") -> name.substringBefore(']', "") + "]"
        else -> name.substringBeforeLast(':')
    }
    return when (bare) {
        "127.0.0.1", "localhost", "[::1]" -> null
        else -> "host_refused"
    }
}

/**
 * The control endpoint's listener: HTTP/1.1 over a plain socket on the phone
 * itself, with nothing in it but reading a request, checking the token, and
 * handing the rest to a [ControlBackend]. Modelled on `ImageLocalApiServer`,
 * whose request reader it uses, so the limits on a request are the same and
 * tried the same way on the JVM.
 *
 * Every route needs the token, and none is answered before it: a caller
 * without one learns nothing, not even which routes exist. There are no CORS
 * headers, and each response closes its connection.
 */
internal class ControlServer(
    private val bindHost: String,
    private val requestedPort: Int,
    /** The token right now. Null, or anything not shaped like one, refuses every request. */
    private val token: () -> String?,
    private val backend: ControlBackend,
    /** What became of the listener and of what it refused, for the audit: started, stopped, failed, denied, denied_host, request_failed. */
    private val onEvent: ((event: String, detail: String) -> Unit)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val deniedDelayMs: Long = DENIED_DELAY_MS,
    /** How a thread waits; a test gives it its own. */
    private val wait: (Long) -> Unit = Thread::sleep,
    private val readTimeoutMs: Long = READ_TIMEOUT_MS,
    private val pauseAfter: Int = PAUSE_AFTER,
    private val pauseWindowMs: Long = PAUSE_WINDOW_MS,
) : Closeable {

    private val running = AtomicBoolean(false)
    private val denials = DenialWindow(pauseAfter, pauseWindowMs)
    private val workerIndex = AtomicInteger(1)

    /** Requests that were answered, and requests that were refused, since the listener started. */
    val handled = AtomicLong(0L)
    val refused = AtomicLong(0L)

    /** Streams being written right now. */
    val streaming = AtomicInteger(0)

    // Includes queued clients. Keep this lock independent of lifecycle joins.
    private val clients = mutableSetOf<Socket>()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerPool: ThreadPoolExecutor? = null

    val boundPort: Int
        get() = serverSocket?.localPort ?: 0

    val isRunning: Boolean
        get() = running.get() && serverSocket?.isClosed == false

    val wrongTokensLately: Int
        get() = denials.count

    /** Connections being served, streams included. */
    val accepted: Int
        get() = synchronized(clients) { clients.size }

    /** At most this many streams are written at once; a further one is refused. */
    val streamsLeft: Int
        get() = (MAX_STREAMS - streaming.get()).coerceAtLeast(0)

    @Synchronized
    fun start(): Int {
        if (!running.compareAndSet(false, true)) return boundPort
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(bindHost), requestedPort), BACKLOG)
        } catch (e: IOException) {
            running.set(false)
            runCatching { socket.close() }
            throw e
        }
        // As many threads as there may be streams and requests at once, and a short line behind them.
        val pool = ThreadPoolExecutor(
            WORKERS, WORKERS, 30L, TimeUnit.SECONDS,
            ArrayBlockingQueue(WORKERS),
        ) { runnable ->
            Thread(runnable, "control-worker-${workerIndex.getAndIncrement()}").apply { isDaemon = true }
        }
        serverSocket = socket
        workerPool = pool
        val thread = Thread({ acceptLoop(socket, pool) }, "control-accept").apply { isDaemon = true }
        acceptThread = thread
        thread.start()
        onEvent?.invoke("started", "$bindHost:${socket.localPort}")
        return socket.localPort
    }

    @Synchronized
    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        // Interrupts alone cannot unblock a socket read or write, so the clients are closed.
        val pending = synchronized(clients) { clients.toList().also { clients.clear() } }
        pending.forEach { client -> runCatching { client.close() } }
        workerPool?.let { pool ->
            pool.shutdownNow()
            runCatching { pool.awaitTermination(2, TimeUnit.SECONDS) }
        }
        workerPool = null
        acceptThread?.let { thread ->
            if (thread !== Thread.currentThread()) runCatching { thread.join(1_000L) }
        }
        acceptThread = null
        onEvent?.invoke("stopped", "")
    }

    private fun acceptLoop(socket: ServerSocket, pool: ThreadPoolExecutor) {
        while (running.get() && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (!running.get() || socket.isClosed) break
                continue
            }
            val registered = synchronized(clients) {
                running.get() && serverSocket === socket && clients.add(client)
            }
            if (!registered) {
                runCatching { client.close() }
                break
            }
            try {
                pool.execute {
                    try {
                        handleClient(client)
                    } finally {
                        synchronized(clients) { clients.remove(client) }
                    }
                }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
                synchronized(clients) { clients.remove(client) }
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = readTimeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                val input = BufferedInputStream(socket.getInputStream(), 8 * 1024)
                val output = socket.getOutputStream()
                val raw = try {
                    ImageLocalApiServer.readHttpRequest(input, output, System.nanoTime() + readTimeoutMs * 1_000_000L, socket)
                } catch (e: ImageLocalApiServer.HttpError) {
                    refuse(output, faultReply(e.statusCode, parseCode(e.statusCode), e.message ?: "The request could not be read."))
                    return
                } catch (_: SocketTimeoutException) {
                    refuse(output, faultReply(408, "timeout", "The request was not read in time."))
                    return
                } catch (_: IOException) {
                    return
                } catch (_: RuntimeException) {
                    refuse(output, faultReply(400, "bad_request", "The request could not be read."))
                    return
                } ?: return

                if (!ControlToken.matches(ControlToken.presented(raw.headers["authorization"]), token())) {
                    refused.incrementAndGet()
                    onEvent?.invoke("denied", "${raw.method} ${raw.path}")
                    // Enough wrong tokens in a minute, and a wrong one is not answered at all for a while. The right one still is.
                    if (denials.denied(clock())) return
                    wait(deniedDelayMs)
                    refuse(output, faultReply(401, "unauthorized", "A bearer token made by this app is needed."))
                    return
                }
                denials.passed()

                val hostFault = controlHostProblem(raw.headers["host"], raw.headers["origin"])
                if (hostFault != null) {
                    refused.incrementAndGet()
                    onEvent?.invoke("denied_host", "${raw.method} ${raw.path}")
                    refuse(output, faultReply(403, hostFault, "The request did not come to this phone's own address."))
                    return
                }

                handled.incrementAndGet()
                serve(
                    ControlRequest(
                        method = raw.method.uppercase(Locale.ROOT),
                        path = raw.path,
                        query = queryOf(raw.rawTarget),
                        headers = raw.headers,
                        body = raw.body,
                    ),
                    output,
                )
            } catch (_: IOException) {
                // The caller went away before its answer was written.
            } catch (_: CancellationException) {
                // The listener stopped in the middle of an answer.
            }
        }
    }

    private fun serve(request: ControlRequest, output: OutputStream) {
        val reply = try {
            runBlocking { backend.handle(request) }
        } catch (e: Fault) {
            Reply.Json(e.status, faultBody(e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return
        } catch (e: Exception) {
            // What went wrong may name a private path; the audit keeps the kind, the caller gets the fact.
            onEvent?.invoke("request_failed", "${request.method} ${request.path}: ${e.javaClass.simpleName}: ${e.message}")
            faultReply(500, "internal", "The request could not be answered.")
        }
        when (reply) {
            is Reply.Json -> writeJson(output, reply)
            is Reply.Bytes -> {
                output.write(head(reply.status, reply.type, reply.body.size))
                output.write(reply.body)
                output.flush()
            }
            Reply.Stream -> {
                // Every stream holds a thread of its own: with all of them taken, the requests behind wait.
                if (streaming.get() >= MAX_STREAMS) {
                    writeJson(output, faultReply(429, "too_many_streams", "At most $MAX_STREAMS streams are written at once."))
                    return
                }
                streaming.incrementAndGet()
                output.write(head(200, STREAM_TYPE, null))
                output.flush()
                try {
                    runBlocking {
                        backend.stream(request) { text ->
                            output.write(text.toByteArray(StandardCharsets.UTF_8))
                            output.flush()
                        }
                    }
                } catch (_: IOException) {
                    // The caller went away, which is how a stream ends.
                } catch (_: CancellationException) {
                    // The listener stopped.
                } finally {
                    streaming.decrementAndGet()
                }
            }
        }
    }

    private fun writeJson(output: OutputStream, reply: Reply.Json) {
        val bytes = reply.body.toByteArray(StandardCharsets.UTF_8)
        output.write(head(reply.status, JSON_TYPE, bytes.size))
        output.write(bytes)
        output.flush()
    }

    private fun refuse(output: OutputStream, reply: Reply.Json) {
        runCatching {
            val bytes = reply.body.toByteArray(StandardCharsets.UTF_8)
            output.write(head(reply.status, JSON_TYPE, bytes.size))
            output.write(bytes)
            output.flush()
        }
    }

    /** No CORS header is ever sent: a page in a browser is not a caller, and `Origin` is refused above in any case. */
    private fun head(status: Int, type: String, length: Int?): ByteArray = buildString {
        append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        append("Content-Type: ").append(type).append("\r\n")
        if (length != null) append("Content-Length: ").append(length).append("\r\n")
        append("Cache-Control: no-store\r\n")
        append("X-Content-Type-Options: nosniff\r\n")
        append("Connection: close\r\n\r\n")
    }.toByteArray(StandardCharsets.ISO_8859_1)

    private fun queryOf(rawTarget: String): Map<String, String> {
        val mark = rawTarget.indexOf('?')
        if (mark < 0) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (piece in rawTarget.substring(mark + 1).split('&')) {
            if (piece.isEmpty()) continue
            val equals = piece.indexOf('=')
            val name = if (equals < 0) piece else piece.substring(0, equals)
            val value = if (equals < 0) "" else piece.substring(equals + 1)
            runCatching { out[decode(name)] = decode(value) }
        }
        return out
    }

    private fun decode(text: String): String = URLDecoder.decode(text, "UTF-8")

    companion object {
        const val JSON_TYPE = "application/json; charset=utf-8"
        const val STREAM_TYPE = "text/event-stream; charset=utf-8"

        /** Threads that may serve at once: four streams are allowed, and the rest take requests. */
        const val WORKERS = 12
        const val MAX_STREAMS = 4
        private const val BACKLOG = 16
        private const val READ_TIMEOUT_MS = 15_000L
        private const val DENIED_DELAY_MS = 250L
        private const val PAUSE_AFTER = 20
        private const val PAUSE_WINDOW_MS = 60_000L

        fun parseCode(status: Int): String = when (status) {
            413 -> "too_large"
            431 -> "headers_too_large"
            501 -> "not_implemented"
            else -> "bad_request"
        }

        fun reason(status: Int): String = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            408 -> "Request Timeout"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            426 -> "Upgrade Required"
            429 -> "Too Many Requests"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            501 -> "Not Implemented"
            503 -> "Service Unavailable"
            else -> "Status"
        }
    }
}

/** How a stream is fed, and what one connection sends: tried on the JVM with a probe of its own. */
internal class ControlHub(
    private val probe: Probe,
    private val intervalMs: Long = INTERVAL_MS,
    private val heartbeatMs: Long = HEARTBEAT_MS,
    private val now: () -> Long = System::currentTimeMillis,
    /** How the loop waits; a test gives it its own clock. */
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    /**
     * What is true right now. [states] are compared with what was sent last
     * and sent when they changed; [events] are sent as they come, since each
     * of them happened once.
     */
    class Sample(val states: Map<String, Any?>, val events: List<Pair<String, Any?>> = emptyList())

    fun interface Probe {
        /** Called on the stream's own thread between waits. */
        suspend fun sample(): Sample
    }

    /** Sends until the caller goes away or the scope is cancelled. A slow probe only delays; nothing is queued behind a writer. */
    suspend fun stream(topics: Set<String>?, write: suspend (event: String, data: String) -> Unit) {
        val last = HashMap<String, Any?>()
        var beatAt = now()
        while (coroutineContext.isActive) {
            val sample = probe.sample()
            for ((topic, value) in sample.states) {
                if (topics != null && topic !in topics) continue
                if (last[topic] == value) continue
                last[topic] = value
                write(topic, AgentJson.write(value))
            }
            for ((event, value) in sample.events) {
                if (topics != null && event !in topics) continue
                write(event, AgentJson.write(value))
            }
            if (now() - beatAt >= heartbeatMs) {
                beatAt = now()
                write("", "")
            }
            wait(intervalMs)
        }
    }

    companion object {
        const val INTERVAL_MS = 300L
        const val HEARTBEAT_MS = 15_000L
    }
}
