package com.mobiinfer.demo.agent

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.ModelInfo
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.agent.online.ChatRoute
import com.mobiinfer.demo.agent.online.OnlineSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * [SelfKnowledge.Facts] as the app stands, read whenever a prompt is built:
 * from preferences and from what is loaded already, so that nothing here
 * starts the engine or reads a disk.
 */
internal class SelfFacts(
    private val app: Context,
    private val prefs: SharedPreferences,
    private val where: () -> SelfKnowledge.Where,
) {

    private val catalog: List<ModelInfo> by lazy {
        runCatching { ModelInfo.availableModelsFor(LlamaEngine.getActiveBackend()) }.getOrDefault(emptyList())
    }

    fun facts(): SelfKnowledge.Facts {
        val loaded = LlamaEngine.loadedModelId
        val id = loaded ?: runCatching { LlamaEngine.getSelectedModel(app).id }.getOrNull()
        val entry = catalog.firstOrNull { it.id == id }
        return SelfKnowledge.Facts(
            modelId = id,
            modelName = entry?.displayName,
            modelLoaded = loaded != null,
            contextTokens = runCatching { LlamaEngine.getContextSize(app) }.getOrNull(),
            backend = runCatching { LlamaEngine.getActiveBackendDescription() }.getOrNull(),
            where = where(),
            onlineModel = ModelPrefsStore.getOnlineApiKey(app)?.let { OnlineSettings.from(prefs).model },
            phone = phone(),
            app = app(),
        )
    }

    /** The app for the prompt: whose it is, its version, when this version was installed, and where its changes are written. */
    private fun app(): String? {
        val short = installed() ?: return null
        return short + "; it is not the upstream IPADS-SAI app, and what changed in each of its builds is in CHANGELOG.md in the " +
            "workspace, which read_file reads"
    }

    /** The app as it is installed, in a line for `model_status`. */
    fun installed(): String? = try {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        val at = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(info.lastUpdateTime))
        "Kira's fork of MobiInfer for Android (kira-rose/Mobiinfer-Android), version ${info.versionName}, installed $at"
    } catch (_: Exception) {
        null
    }

    /** The maker and model, and what its owner calls it; the agent called this phone a Fold 7 once. */
    private fun phone(): String {
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim().replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString()
        }
        val name = try {
            Settings.Global.getString(app.contentResolver, "device_name")?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
        return (if (name != null) "$model named \"$name\"" else model) + ", Android ${Build.VERSION.RELEASE}"
    }
}

/** The route as the prompt and the tools speak of it. */
internal fun ChatRoute.asWhere(): SelfKnowledge.Where =
    if (this == ChatRoute.ONLINE) SelfKnowledge.Where.ONLINE else SelfKnowledge.Where.PHONE

/** "the online model" or "the phone's own model". */
internal fun SelfKnowledge.Where.named(): String = if (this == SelfKnowledge.Where.ONLINE) "the online model" else "the phone's own model"
