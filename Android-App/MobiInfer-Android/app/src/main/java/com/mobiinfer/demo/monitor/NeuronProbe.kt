package com.mobiinfer.demo.monitor

import androidx.annotation.Keep

/** Optional JNI extension. Older prebuilt engines can still show the rest of the dashboard. */
@Keep
internal object NeuronProbe {
    private external fun nativeSession(): Long
    external fun arm(session: Long, enabled: Boolean): Boolean
    external fun take(session: Long): FloatArray?
    external fun nativeLab(session: Long, prompt: ByteArray, changes: IntArray): Any
    external fun nativeRequestLabAbort()
    external fun nativeLabJson(session: Long, op: String, payload: ByteArray): ByteArray

    private var supported = true

    fun session(): Long {
        if (!supported) return 0L
        return try {
            nativeSession()
        } catch (_: UnsatisfiedLinkError) {
            supported = false
            0L
        }
    }
}
