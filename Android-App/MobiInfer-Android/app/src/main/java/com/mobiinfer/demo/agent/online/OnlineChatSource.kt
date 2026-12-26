package com.mobiinfer.demo.agent.online

import com.mobiinfer.demo.LocalServerChatClient
import com.mobiinfer.demo.LocalServerChatClient.ChatCompletionRequest
import com.mobiinfer.demo.LocalServerChatClient.ChatMessage
import com.mobiinfer.demo.LocalServerChatClient.LocalServerHttpException
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.ChatCompletionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Why an online call did not answer. The message never contains the key. */
class OnlineException(message: String, cause: Throwable? = null) : IOException(message, cause) {

    companion object {
        private fun hide(text: String, key: String) = if (key.isBlank()) text else text.replace(key, "***")

        /** A connection that failed, said plainly. */
        fun unreachable(problem: Throwable, key: String): OnlineException = OnlineException(
            hide(
                when (problem) {
                    is UnknownHostException -> "The online model's address could not be reached: no network, or the endpoint is wrong."
                    is SocketTimeoutException -> "The online model did not answer in time."
                    is InterruptedIOException -> "The connection to the online model was lost."
                    else -> "The online model could not be reached: ${problem.message ?: problem.javaClass.simpleName}"
                },
                key,
            ),
            problem,
        )

        /** A server that answered with an error, in a sentence; what it said is kept short. */
        fun refused(status: Int, body: String, key: String): OnlineException {
            val reason = when (status) {
                401, 403 -> "the key was not accepted"
                402 -> "the account has no credit left"
                404 -> "there is no such model or endpoint"
                429 -> "the service is busy just now"
                in 500..599 -> "the service failed on its side"
                else -> "it was refused"
            }
            val said = runCatching {
                ((LocalServerChatClient.MinimalJson.parse(body) as? Map<*, *>)?.get("error") as? Map<*, *>)?.get("message") as? String
            }.getOrNull()
            return OnlineException(
                hide("The online model answered HTTP $status: $reason" + (said?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""), key),
            )
        }
    }
}

/** The request in the OpenAI shape, for an endpoint that is not the phone's own server. */
internal object OnlineRequest {
    private val JSON = "application/json; charset=utf-8".toMediaType()

    fun http(url: String, request: ChatCompletionRequest, settings: OnlineSettings, key: String): Request =
        Request.Builder()
            .url(address(url))
            .header("Authorization", "Bearer $key")
            .header("Accept", "text/event-stream")
            .header("User-Agent", "MobiInfer-Agent/0.5 (Android)")
            .post(body(request, settings).toRequestBody(JSON))
            .build()

    /** The endpoint as an address, or why it is not one, in a sentence. */
    fun address(url: String): HttpUrl = try {
        url.toHttpUrl()
    } catch (e: IllegalArgumentException) {
        throw OnlineException("The endpoint is not a valid address: it has to start with https://", e)
    }

    /**
     * Always the same fields in the same order, so what the server kept of an
     * earlier request (its prefix cache) still matches. Nothing of the phone's
     * own server is in it: no sampling but temperature, and that only when the
     * model is not thinking.
     */
    fun body(request: ChatCompletionRequest, settings: OnlineSettings): String {
        val fields = linkedMapOf<String, Any?>(
            "model" to settings.model,
            "stream" to true,
            "stream_options" to mapOf("include_usage" to true),
            "messages" to request.messages.map(::message),
            "max_tokens" to (request.maxTokens?.takeIf { it > 0 } ?: settings.maxTokens),
        )
        if (settings.thinking == Thinking.OFF) {
            request.sampling.temperature?.takeIf { it.isFinite() }?.let { fields["temperature"] = it }
        } else {
            fields["thinking"] = mapOf("type" to "enabled")
            settings.thinking.effort?.let { fields["reasoning_effort"] = it }
        }
        request.toolsRawJson?.trim()?.takeIf { it.isNotEmpty() }?.let { fields["tools"] = LocalServerChatClient.MinimalJson.parse(it) }
        return AgentJson.write(fields)
    }

    private fun message(message: ChatMessage): Map<String, Any?> = when (message) {
        is ChatMessage.System -> mapOf("role" to "system", "content" to message.content)
        is ChatMessage.User -> mapOf("role" to "user", "content" to content(message))
        is ChatMessage.Assistant -> linkedMapOf<String, Any?>("role" to "assistant", "content" to message.content).apply {
            if (message.toolCalls.isNotEmpty()) {
                put(
                    "tool_calls",
                    message.toolCalls.map { mapOf("id" to it.id, "type" to it.type, "function" to mapOf("name" to it.name, "arguments" to it.arguments)) },
                )
            }
            // With tools in the request the reasoning of every earlier turn has to come back, or the API refuses.
            message.reasoningContent?.let { put("reasoning_content", it) }
        }
        is ChatMessage.Tool -> mapOf("role" to "tool", "tool_call_id" to message.toolCallId, "content" to message.content)
    }

    /** Plain text, or the pictures first and then the text, as the phone's own server takes them. */
    private fun content(message: ChatMessage.User): Any =
        if (message.imageDataUris.isEmpty()) {
            message.text
        } else {
            message.imageDataUris.map { mapOf("type" to "image_url", "image_url" to mapOf("url" to it)) } +
                mapOf("type" to "text", "text" to message.text)
        }
}

/**
 * Streams one chat completion from an OpenAI-compatible endpoint on the
 * internet. Its own client, with no address guard (the host is the user's
 * own) and no call timeout (a long answer is not a stalled one); cancelling
 * the turn closes the connection.
 */
class OnlineChatSource(
    private val calls: Call.Factory = client(),
    private val settings: () -> OnlineSettings,
    private val key: () -> String?,
) : ChatCompletionSource {

    override fun stream(request: ChatCompletionRequest): Flow<StreamEvent> = channelFlow {
        withContext(Dispatchers.IO) { answer(request) }
    }

    private suspend fun ProducerScope<StreamEvent>.answer(request: ChatCompletionRequest) {
        val config = settings()
        val secret = key()?.trim().orEmpty()
        if (secret.isEmpty()) throw OnlineException("No key is saved for the online model.")
        val call = calls.newCall(OnlineRequest.http(config.completionsUrl, request, config, secret))
        // Cancelling the turn closes the connection, whether it is waiting for the answer or reading it.
        currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        val response = suspendCancellableCoroutine<Response> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(OnlineException.unreachable(e, secret))

                override fun onResponse(call: Call, response: Response) = continuation.resume(response)
            })
        }
        response.use {
            if (!it.isSuccessful) throw OnlineException.refused(it.code, it.body?.string().orEmpty(), secret)
            val source = it.body?.source() ?: throw OnlineException("The online model sent no answer.")
            val reader = BufferedReader(InputStreamReader(source.inputStream(), Charsets.UTF_8))
            try {
                LocalServerChatClient.parseSseStream(reader) { event -> send(event) }
            } catch (e: OnlineException) {
                throw e
            } catch (e: LocalServerHttpException) {
                throw OnlineException.refused(e.statusCode, e.errorBody, secret)
            } catch (e: IOException) {
                // The answer stopped on the way: said in a sentence, not as a socket's word for it.
                throw OnlineException.unreachable(e, secret)
            }
        }
    }

    companion object {
        fun client(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()

        /**
         * Checks a [key] against the endpoint with the cheapest call there is,
         * the list of its models: null when it is accepted, else why not. The
         * reason never contains the key.
         */
        suspend fun check(settings: OnlineSettings, key: String, calls: Call.Factory = checking): String? {
            val secret = key.trim()
            return try {
                val request = Request.Builder()
                    .url(OnlineRequest.address(settings.endpoint.trim().trimEnd('/') + "/models"))
                    .header("Authorization", "Bearer $secret")
                    .get()
                    .build()
                calls.await(request).use { response ->
                    if (response.isSuccessful) {
                        null
                    } else {
                        OnlineException.refused(response.code, response.body?.string().orEmpty(), secret).message
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OnlineException) {
                e.message
            } catch (e: Exception) {
                OnlineException.unreachable(e, secret).message
            }
        }

        /** The same client with a short leash: a key check is not a long answer. */
        private val checking: Call.Factory by lazy { client().newBuilder().readTimeout(20, TimeUnit.SECONDS).build() }

        private suspend fun Call.Factory.await(request: Request): Response = suspendCancellableCoroutine { continuation ->
            val call = newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) = continuation.resume(response)
            })
        }
    }
}
