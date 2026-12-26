package com.mobiinfer.demo.agent.secrets

import com.mobiinfer.demo.agent.device.SecretShapes

/**
 * A key pasted into the chat. Two were on the first evening, each sent on to
 * the model and kept in the conversation's file. Found by its shape, it is
 * offered a place in the store instead, and the message goes on with a
 * reference in its place that a plugin can use.
 *
 * Pure, so the naming and the reference are tried on the JVM.
 */
object PastedKey {

    /** The first key-shaped run in [text], or null when there is none. */
    fun inText(text: String): String? = SecretShapes.first(text)

    /** A name for a key that came with none: "key", or "key-2", "key-3", past the ones already taken. */
    fun suggestName(taken: Collection<String>): String {
        var number = 1
        while (true) {
            val name = if (number == 1) "key" else "key-$number"
            if (name !in taken) return name
            number++
        }
    }

    /** [text] with the key in it replaced by a reference to the secret saved as [name]. */
    fun referred(text: String, name: String): String {
        val key = SecretShapes.first(text) ?: return text
        return text.replace(key, "\${secret:$name}")
    }
}
