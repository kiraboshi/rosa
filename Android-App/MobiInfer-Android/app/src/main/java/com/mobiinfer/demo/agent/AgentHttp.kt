package com.mobiinfer.demo.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.GzipSource
import okio.buffer
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/**
 * HTTP access for the agent tools. Every request passes [AddressGuard], and
 * the client resolves names through the same guard, so a tool cannot reach
 * the phone's own or a private address even if it is told to.
 *
 * A request can be cancelled: when the coroutine awaiting it is cancelled the
 * underlying call is closed at once instead of running to its timeout.
 *
 * [callFactory] is the app's client, or a fake in tests.
 */
internal class AgentHttp(private val callFactory: Call.Factory, private val guard: AddressGuard) {

    class Reply(
        val status: Int,
        /** The address this reply came from; redirects are not followed here. */
        val url: HttpUrl,
        val headers: Headers,
        val body: ByteArray,
        /** The body was larger than the limit for this request and was cut. */
        val truncated: Boolean,
    ) {
        fun header(name: String): String? = headers[name]
    }

    /** [maxBytes] bounds what is read from the body; a larger body is cut and reported as [Reply.truncated]. */
    suspend fun get(url: HttpUrl, headers: Map<String, String> = emptyMap(), maxBytes: Int = DEFAULT_MAX_BYTES): Reply =
        send(Request.Builder().url(url).get(), headers, maxBytes)

    suspend fun post(
        url: HttpUrl,
        contentType: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): Reply = send(
        Request.Builder().url(url).post(body.toRequestBody(contentType.toMediaType())),
        headers,
        maxBytes,
    )

    /**
     * Any method, with an optional body: what a plugin's `mobi.http` uses. A
     * GET or HEAD carries no body. Redirects are not followed, as nowhere here,
     * so a request with a secret in it goes to the host it named and no other.
     */
    suspend fun exchange(
        method: String,
        url: HttpUrl,
        headers: Map<String, String> = emptyMap(),
        contentType: String? = null,
        body: ByteArray? = null,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): Reply {
        val upper = method.trim().uppercase()
        require(upper in METHODS) { "method is one of ${METHODS.joinToString(", ")}" }
        require(upper !in BODILESS || body == null) { "method $upper carries no body" }
        val payload = body?.let { it.toRequestBody(contentType?.toMediaType()) }
        return send(Request.Builder().url(url).method(upper, payload), headers, maxBytes)
    }

    private suspend fun send(builder: Request.Builder, headers: Map<String, String>, maxBytes: Int): Reply {
        val request = builder.header("User-Agent", USER_AGENT)
            .apply { for ((name, value) in headers) header(name, value) }
            .build()
        // Checked here for every request, because the client's DNS hook is only
        // consulted for names, never for a literal address such as 127.0.0.1.
        // Resolving a name is itself a network call, so it stays off the caller's thread.
        withContext(Dispatchers.IO) { guard.checkHost(request.url.host) }
        return suspendCancellableCoroutine { continuation ->
            val call = callFactory.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // Ignored if the coroutine was cancelled in the meantime.
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = runCatching { readBody(response, maxBytes) }
                    response.close()
                    continuation.resumeWith(outcome)
                }
            })
        }
    }

    /**
     * Reads up to [maxBytes]. One more read tells whether the body ended there
     * (not cut) or has more (cut).
     */
    private fun readBody(response: Response, maxBytes: Int): Reply {
        val source = response.body.source()
        // The client inflates only what it asked for on its own. A request that said so itself, as the search did,
        // would otherwise read compressed bytes as text, and every search failed as "not JSON".
        val read = if (response.header("Content-Encoding")?.contains("gzip", ignoreCase = true) == true) {
            GzipSource(source).buffer()
        } else {
            source
        }
        val buffer = Buffer()
        var complete = false
        while (buffer.size <= maxBytes && !complete) {
            if (read.read(buffer, CHUNK_BYTES) == -1L) complete = true
        }
        return Reply(
            status = response.code,
            url = response.request.url,
            headers = response.headers,
            body = buffer.readByteString(minOf(buffer.size, maxBytes.toLong())).toByteArray(),
            truncated = !complete,
        )
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 8 * 1024 * 1024
        private const val CHUNK_BYTES = 8192L
        private const val USER_AGENT = "MobiInfer-Agent/0.5 (Android)"
        private val METHODS = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")
        private val BODILESS = setOf("GET", "HEAD")

        /**
         * The app's client. Names are resolved through [guard] for the
         * connection itself, so a name cannot answer differently at connect
         * time. It never uses a network proxy, because a proxy would resolve
         * names itself and bypass the guard.
         */
        fun create(guard: AddressGuard): AgentHttp = AgentHttp(
            OkHttpClient.Builder()
                .dns(guard.dns)
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(90, TimeUnit.SECONDS)
                .build(),
            guard,
        )
    }
}
