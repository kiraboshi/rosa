package com.mobiinfer.demo.agent.device

import android.content.ContentResolver
import android.content.Context
import android.provider.Settings
import java.io.InputStream
import kotlin.math.min

/**
 * [SystemActions] on a real phone. Reading most settings needs no grant;
 * changing them needs WRITE_SECURE_SETTINGS, which only adb can give, and
 * so does reading the whole log.
 */
class AndroidSystemActions(private val context: Context) : SystemActions {

    private val resolver: ContentResolver get() = context.contentResolver

    override fun get(namespace: String, key: String): String? = try {
        when (namespace) {
            "system" -> Settings.System.getString(resolver, key)
            "secure" -> Settings.Secure.getString(resolver, key)
            else -> Settings.Global.getString(resolver, key)
        }
    } catch (e: SecurityException) {
        throw IllegalArgumentException("Android keeps $namespace.$key to itself.")
    }

    @Suppress("DEPRECATION")
    override fun put(namespace: String, key: String, value: String?): String {
        // putString is what there is for a value of any kind, old as it is; null clears the setting.
        val done = try {
            when (namespace) {
                "system" -> Settings.System.putString(resolver, key, value)
                "secure" -> Settings.Secure.putString(resolver, key, value)
                else -> Settings.Global.putString(resolver, key, value)
            }
        } catch (e: SecurityException) {
            throw IllegalArgumentException(
                "Android would not let the app change $namespace.$key: it needs the WRITE_SECURE_SETTINGS grant, " +
                    "which only adb can give (the app's Permissions & access screen says how).",
            )
        }
        return when {
            !done -> "Android did not take the change to $namespace.$key."
            value == null -> "Cleared $namespace.$key."
            else -> "Set $namespace.$key to $value."
        }
    }

    override fun log(): String = try {
        ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", LINES.toString())
            .redirectErrorStream(true)
            .start()
            .let { process ->
                val text = read(process.inputStream, MAX_CHARS)
                process.waitFor()
                text
            }
    } catch (e: Exception) {
        ""
    }

    private fun read(input: InputStream, limit: Int): String {
        val text = StringBuilder()
        val buffer = CharArray(8192)
        input.bufferedReader().use { reader ->
            while (text.length < limit) {
                val count = reader.read(buffer)
                if (count < 0) break
                text.append(buffer, 0, min(count, limit - text.length))
            }
        }
        return text.toString()
    }

    private companion object {
        /** The last lines of the log asked for; what is kept of them is the tool's choice. */
        const val LINES = 4000
        const val MAX_CHARS = 400_000
    }
}
