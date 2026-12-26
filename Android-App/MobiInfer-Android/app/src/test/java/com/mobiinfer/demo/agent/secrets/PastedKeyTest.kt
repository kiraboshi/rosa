package com.mobiinfer.demo.agent.secrets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** A key pasted into the chat: found, given a name, and referred to in the message's place. */
class PastedKeyTest {

    /** Made up, with the shape of a key. */
    private val key = "sk_" + "Zz9Yy8Xx7".repeat(4)

    @Test
    fun aPastedKeyIsFoundNamedAndReplaced() {
        assertNull(PastedKey.inText("set an alarm for seven and read /data/local/tmp/x"))
        assertEquals(key, PastedKey.inText("use $key for the deepseek api please"))

        assertEquals("key", PastedKey.suggestName(emptyList()))
        assertEquals("key-2", PastedKey.suggestName(listOf("key", "deepseek")))
        assertEquals("key-3", PastedKey.suggestName(listOf("key", "key-2")))

        assertEquals("use \${secret:key} for the deepseek api please", PastedKey.referred("use $key for the deepseek api please", "key"))
        // The same key twice: both go, and nothing key-shaped is left to be asked about again.
        val twice = PastedKey.referred("$key and again $key", "key")
        assertFalse(twice.contains(key))
        assertNull(PastedKey.inText(twice))
        assertEquals("nothing here", PastedKey.referred("nothing here", "key"))
    }
}
