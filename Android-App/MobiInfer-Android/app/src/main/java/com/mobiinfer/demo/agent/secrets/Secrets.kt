package com.mobiinfer.demo.agent.secrets

import android.content.Context
import java.io.File

/** The app's store of secrets for plugins, one, under its private files. */
object Secrets {

    @Volatile
    private var made: SecretStore? = null

    fun store(context: Context): SecretStore = made ?: synchronized(this) {
        made ?: SecretStore(File(context.applicationContext.filesDir, "secrets"), KeystoreProtector()).also { made = it }
    }

    /** The names saved, for a list or a prompt; never the values. */
    fun names(context: Context): List<String> = runCatching { store(context).names() }.getOrDefault(emptyList())
}
