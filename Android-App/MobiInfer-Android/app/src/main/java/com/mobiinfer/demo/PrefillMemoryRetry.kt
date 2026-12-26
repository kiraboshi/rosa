package com.mobiinfer.demo

import kotlinx.coroutines.CancellationException

/**
 * A model request made once more when the phone ran short of memory for its
 * prefill ([ServerFirstChatBridge.isPrefillMemoryShortage]): what the app can
 * let go of is let go of, the system is given a moment to take it back, and
 * the request is made again.
 *
 * A request that has already shown something is never made again, and nothing
 * is made again more than once: the second failure is the caller's, as the
 * first would have been.
 */
internal class PrefillMemoryRetry(
    private val release: () -> Unit,
    private val wait: suspend () -> Unit,
) {
    @Volatile
    private var shown = false

    /** Called for whatever the request passes on while it runs. */
    fun showing() {
        shown = true
    }

    suspend fun <T> attempt(request: suspend () -> T): T = try {
        request()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        if (shown || !ServerFirstChatBridge.isPrefillMemoryShortage(e)) throw e
        // Letting go is the app's own business: a failure there is not the turn's.
        try {
            release()
        } catch (_: Exception) {
        }
        wait()
        request()
    }
}
