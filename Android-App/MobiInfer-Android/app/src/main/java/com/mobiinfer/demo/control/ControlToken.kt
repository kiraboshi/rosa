package com.mobiinfer.demo.control

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * What a caller shows to be the user at the control endpoint: a token this
 * app made, told to nobody but the user, in Settings. Whoever holds one may do
 * what the user can, so it is long, random, compared without regard for where
 * two of them differ, and never written anywhere: not to a log, not to an
 * answer, not into a prompt.
 */
internal object ControlToken {

    const val PREFIX = "mctl-"
    private const val BYTES = 32
    private const val HEX_LENGTH = BYTES * 2
    const val LENGTH = PREFIX.length + HEX_LENGTH
    private const val HEX = "0123456789abcdef"

    /** 32 bytes from [random], as `mctl-` and 64 hex characters. */
    fun generate(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(BYTES)
        random.nextBytes(bytes)
        val out = StringBuilder(LENGTH).append(PREFIX)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    /** The token in an `Authorization: Bearer …` header, or null when there is none. */
    fun presented(authorization: String?): String? {
        val raw = authorization?.trim() ?: return null
        if (!raw.regionMatches(0, "Bearer ", 0, 7, ignoreCase = true)) return null
        return raw.substring(7).trim().takeIf { it.isNotEmpty() }
    }

    /** True only when [presented] is [expected] all the way through; a token that is not shaped like one matches nothing. */
    fun matches(presented: String?, expected: String?): Boolean {
        if (expected == null || !valid(expected)) return false
        if (presented == null || presented.length != LENGTH) return false
        return MessageDigest.isEqual(
            presented.toByteArray(StandardCharsets.UTF_8),
            expected.toByteArray(StandardCharsets.UTF_8),
        )
    }

    fun valid(token: String): Boolean =
        token.length == LENGTH && token.startsWith(PREFIX) && token.drop(PREFIX.length).all { it in HEX }

    /** The last four characters: enough to tell two tokens apart on a status line, and no part of one that opens anything. */
    fun hint(token: String): String = token.takeLast(4)
}
