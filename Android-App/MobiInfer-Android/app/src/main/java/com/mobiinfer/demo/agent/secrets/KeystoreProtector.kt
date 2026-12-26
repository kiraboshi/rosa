package com.mobiinfer.demo.agent.secrets

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [Protector] with a key the phone's keystore makes and keeps. The key never
 * leaves the keystore, so what it sealed cannot be read on another phone, or
 * after a return to factory settings; the sealed form is [AesGcmProtector]'s.
 */
internal class KeystoreProtector(private val alias: String = ALIAS) : Protector {

    private val key: SecretKey by lazy { make() }
    private val aes: AesGcmProtector by lazy { AesGcmProtector { key } }

    override fun seal(plain: ByteArray): ByteArray = aes.seal(plain)

    override fun open(sealed: ByteArray): ByteArray = aes.open(sealed)

    /** The key under [alias], made the first time. */
    private fun make(): SecretKey {
        val keystore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (keystore.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "mobiinfer.secrets.v1"
    }
}

/**
 * AES-GCM with a key given: the keystore's on the phone, any key in a test.
 * A sealed value is the length of the IV, the IV, then the ciphertext with
 * its tag; a changed byte anywhere makes the whole of it unreadable.
 */
class AesGcmProtector(private val key: () -> SecretKey) : Protector {

    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        return byteArrayOf(iv.size.toByte()) + iv + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray {
        require(sealed.size > 1) { "Nothing sealed here" }
        val length = sealed[0].toInt()
        require(length in 12..16 && sealed.size > 1 + length) { "Not a sealed value" }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 1, length))
        return cipher.doFinal(sealed, 1 + length, sealed.size - 1 - length)
    }

    private companion object {
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
    }
}
