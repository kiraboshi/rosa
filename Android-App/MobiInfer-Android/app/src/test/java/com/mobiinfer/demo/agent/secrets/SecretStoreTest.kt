package com.mobiinfer.demo.agent.secrets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** The secrets a plugin may use: sealed on disk, read back with the key alone, and named safely. */
class SecretStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun key(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun store(with: SecretKey = key(), folder: File = File(tempFolder.root, "secrets")) =
        SecretStore(folder, AesGcmProtector { with })

    /** A made-up value with the shape of a key; no real one is ever written into a test. */
    private val madeUp = "sk_" + "Aa1Bb2Cc3Dd4".repeat(3)

    @Test
    fun aSecretIsSealedOnDiskAndReadBackWithTheKeyAlone() {
        val key = key()
        val store = store(key)
        assertEquals(emptyList<String>(), store.names())
        assertNull(store.get("deepseek"))

        // Typed with a newline at the end, as a pasted key often has one.
        store.put("deepseek", madeUp + "\n")

        assertEquals(listOf("deepseek"), store.names())
        assertEquals(madeUp, store.get("deepseek"))
        val onDisk = File(tempFolder.root, "secrets/deepseek").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("the value is not on disk as it was typed", onDisk.contains(madeUp))
        // With another key, as after a return to factory settings: nothing is read back, and it is said which.
        val elsewhere = store(key())
        assertNull(elsewhere.get("deepseek"))
        assertEquals(listOf("deepseek"), elsewhere.unreadable())
        assertEquals(emptyList<String>(), store(key).unreadable())
    }

    @Test
    fun aChangedByteMakesAValueUnreadableRatherThanWrong() {
        val store = store()
        store.put("brave", madeUp)
        val file = File(tempFolder.root, "secrets/brave")
        val sealed = file.readBytes()
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        file.writeBytes(sealed)

        assertNull(store.get("brave"))
        assertEquals(listOf("brave"), store.unreadable())
    }

    @Test
    fun savingAgainReplacesAndForgettingEndsIt() {
        val store = store()
        store.put("zeta", "z".repeat(24))
        store.put("alpha", "a".repeat(24))
        store.put("zeta", "y".repeat(24))
        assertEquals(listOf("alpha", "zeta"), store.names())
        assertEquals("y".repeat(24), store.get("zeta"))
        assertTrue(store.remove("zeta"))
        assertFalse(store.remove("zeta"))
        assertEquals(listOf("alpha"), store.names())
        assertFalse(File(tempFolder.root, "secrets/zeta").exists())
    }

    @Test
    fun aNameIsASafeFileName() {
        val store = store()
        store.put("a.b_c-d9", madeUp)
        assertEquals(madeUp, store.get("a.b_c-d9"))
        for (notAName in listOf("../x", "/x", "Deep Seek", "", "a".repeat(49), "_x", ".hidden", "x/y")) {
            val refused = assertThrows(notAName, IllegalArgumentException::class.java) { store.put(notAName, madeUp) }
            assertTrue(notAName, refused.message!!.startsWith("A secret's name is 1 to 48 lower-case letters, digits, '.', '_' or '-', starting with a letter or digit; "))
            // Nor is one a way to read or remove a file.
            assertNull(notAName, store.get(notAName))
            assertFalse(notAName, store.remove(notAName))
        }
        assertEquals(listOf("a.b_c-d9"), store.names())
        assertTrue(File(tempFolder.root, "x").notExists())
    }

    @Test
    fun aValueHasToBeSomethingAndNotAWholePage() {
        val store = store()
        for (nothing in listOf("", "   ", "\n")) {
            assertThrows(nothing, IllegalArgumentException::class.java) { store.put("x", nothing) }
        }
        assertThrows(IllegalArgumentException::class.java) { store.put("x", "v".repeat(8_193)) }
        assertEquals(emptyList<String>(), store.names())
    }

    @Test
    fun whatCannotBeSealedIsNotWrittenAndTheOldValueStays() {
        var broken = false
        val store = SecretStore(File(tempFolder.root, "secrets"), object : Protector {
            override fun seal(plain: ByteArray): ByteArray = if (broken) throw IOException("keystore closed") else plain
            override fun open(sealed: ByteArray): ByteArray = sealed
        })
        store.put("deepseek", madeUp)
        broken = true
        assertThrows(IOException::class.java) { store.put("deepseek", "another-made-up-value-1234567890") }
        assertEquals(madeUp, store.get("deepseek"))
        assertEquals(listOf("deepseek"), File(tempFolder.root, "secrets").list()!!.toList())
    }

    @Test
    fun theSealedFormStartsWithTheLengthOfItsIv() {
        val key = key()
        val protector = AesGcmProtector { key }
        val sealed = protector.seal("hello".toByteArray())
        // AES-GCM's IV is 12 bytes, the tag 16: the length byte, the IV, five bytes, the tag.
        assertEquals(12, sealed[0].toInt())
        assertEquals(1 + 12 + 5 + 16, sealed.size)
        assertEquals("hello", String(protector.open(sealed)))
        for (notSealed in listOf(ByteArray(0), byteArrayOf(12), byteArrayOf(3, 1, 2, 3))) {
            assertThrows(IllegalArgumentException::class.java) { protector.open(notSealed) }
        }
    }

    private fun File.notExists(): Boolean = !exists()
}
