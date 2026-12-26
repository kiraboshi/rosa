package com.mobiinfer.demo.agent

import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.reflect.KClass

/**
 * An [AgentHttp] whose server is a function of the request. The responder
 * returns a reply or throws an [IOException] to fail the connection.
 */
internal class FakeHttp(private val respond: (Request) -> Response) : Call.Factory {
    val requests = CopyOnWriteArrayList<Request>()
    val cancelled = AtomicBoolean(false)

    /** When set, calls are accepted and never answered, like a stalled connection. */
    var hang = false

    override fun newCall(request: Request): Call {
        requests += request
        return FakeCall(request)
    }

    private inner class FakeCall(private val callRequest: Request) : Call {
        override fun request(): Request = callRequest

        override fun execute(): Response = throw UnsupportedOperationException("The app only enqueues calls")

        override fun enqueue(responseCallback: Callback) {
            if (hang) return
            val outcome = runCatching { respond(callRequest) }
            outcome.fold(
                onSuccess = { responseCallback.onResponse(this, it) },
                onFailure = { responseCallback.onFailure(this, it as? IOException ?: IOException(it)) },
            )
        }

        override fun cancel() {
            cancelled.set(true)
        }

        override fun isExecuted(): Boolean = true

        override fun isCanceled(): Boolean = cancelled.get()

        override fun timeout(): Timeout = Timeout.NONE

        override fun addEventListener(eventListener: EventListener) {}

        override fun <T : Any> tag(type: KClass<T>): T? = null

        override fun <T> tag(type: Class<out T>): T? = null

        override fun <T : Any> tag(type: KClass<T>, computeIfAbsent: () -> T): T = computeIfAbsent()

        override fun <T : Any> tag(type: Class<T>, computeIfAbsent: () -> T): T = computeIfAbsent()

        override fun clone(): Call = FakeCall(callRequest)
    }
}

/** A reply with the given status and raw body. */
internal fun raw(request: Request, code: Int, bytes: ByteArray, vararg headers: Pair<String, String>): Response =
    Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("status $code")
        .headers(Headers.headersOf(*headers.flatMap { listOf(it.first, it.second) }.toTypedArray()))
        .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
        .build()

internal fun status(request: Request, code: Int, body: String = "", vararg headers: Pair<String, String>): Response =
    raw(request, code, body.toByteArray(), *headers)

/** A 200 reply with a body. */
internal fun ok(request: Request, body: String, vararg headers: Pair<String, String>): Response =
    status(request, 200, body, *headers)

/** One public address, used where a test does not care which host it names. */
internal val PUBLIC_ADDRESS: InetAddress = InetAddress.getByName("93.184.216.34")

/** An [AddressGuard] that lets every host through to [PUBLIC_ADDRESS]. */
internal fun openGuard(): AddressGuard = AddressGuard({ listOf(PUBLIC_ADDRESS) }) { emptyList() }

/** An [AgentHttp] over a fake server, for tests that do not care about addresses. */
internal fun fakeHttp(respond: (Request) -> Response): AgentHttp = AgentHttp(FakeHttp(respond), openGuard())
