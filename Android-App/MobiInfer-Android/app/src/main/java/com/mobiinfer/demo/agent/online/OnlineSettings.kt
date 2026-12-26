package com.mobiinfer.demo.agent.online

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.R

/** How much the online model thinks before it answers; the levels DeepSeek names. */
enum class Thinking(val effort: String?) {
    OFF(null),
    LOW("low"),
    HIGH("high"),
    MAX("max"),
    ;

    /** The level's name on screen. */
    @StringRes
    fun label(): Int = when (this) {
        OFF -> R.string.online_thinking_off
        LOW -> R.string.online_thinking_low
        HIGH -> R.string.online_thinking_high
        MAX -> R.string.online_thinking_max
    }
}

/**
 * The online model: where it is called and how. Kept in the app's own
 * preferences and read before every call, so a change applies to the next turn.
 */
data class OnlineSettings(
    val endpoint: String = DEFAULT_ENDPOINT,
    val model: String = DEFAULT_MODEL,
    val thinking: Thinking = Thinking.LOW,
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
    /** Tokens the online model is allowed to see at once, so a long chat is still summarised and cost stays bounded. */
    val contextWindow: Int = DEFAULT_CONTEXT_WINDOW,
) {
    /** The address a completion is posted to: the endpoint with the usual path, unless it already ends with it. */
    val completionsUrl: String
        get() = endpoint.trim().trimEnd('/').let { if (it.endsWith(COMPLETIONS_PATH)) it else it + COMPLETIONS_PATH }

    /** Whether pictures can be sent: DeepSeek documents vision for its Flash models only. */
    val takesPictures: Boolean get() = !model.startsWith("deepseek-v4-pro")

    fun save(preferences: SharedPreferences) {
        preferences.edit()
            .putString(KEY_ENDPOINT, endpoint.trim())
            .putString(KEY_MODEL, model.trim())
            .putString(KEY_THINKING, thinking.name)
            .putInt(KEY_MAX_TOKENS, maxTokens)
            .putInt(KEY_CONTEXT, contextWindow)
            .apply()
    }

    companion object {
        const val KEY_ENDPOINT = "online_endpoint"
        const val KEY_MODEL = "online_model"
        const val KEY_THINKING = "online_thinking"
        const val KEY_MAX_TOKENS = "online_max_tokens"
        const val KEY_CONTEXT = "online_context_window"
        const val KEY_API_KEY = "online_api_key"

        /** Where the key is kept is ModelPrefsStore's business, like the Brave key's. */
        const val DEFAULT_ENDPOINT = "https://api.deepseek.com"
        const val DEFAULT_MODEL = "deepseek-flash"
        const val DEFAULT_MAX_TOKENS = 8_192
        const val DEFAULT_CONTEXT_WINDOW = 131_072
        private const val COMPLETIONS_PATH = "/chat/completions"

        /** The models DeepSeek serves. Another id is passed on as written, for another endpoint. */
        val MODELS = listOf("deepseek-flash", "deepseek-v4-pro")

        fun from(preferences: SharedPreferences): OnlineSettings = OnlineSettings(
            endpoint = preferences.getString(KEY_ENDPOINT, "")?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ENDPOINT,
            model = preferences.getString(KEY_MODEL, "")?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_MODEL,
            thinking = preferences.getString(KEY_THINKING, null)?.let { name -> Thinking.entries.firstOrNull { it.name == name } } ?: Thinking.LOW,
            maxTokens = preferences.getInt(KEY_MAX_TOKENS, DEFAULT_MAX_TOKENS).takeIf { it > 0 } ?: DEFAULT_MAX_TOKENS,
            contextWindow = preferences.getInt(KEY_CONTEXT, DEFAULT_CONTEXT_WINDOW).takeIf { it > 0 } ?: DEFAULT_CONTEXT_WINDOW,
        )

        fun from(context: Context): OnlineSettings = from(ModelPrefsStore.prefs(context))
    }
}

/** Where a conversation's turns go. */
enum class ChatRoute { ON_DEVICE, ONLINE }

/**
 * Which conversations go to the online model. Every other, and every new one,
 * stays on the phone; a conversation keeps its route until it is switched.
 */
object ModelRoute {
    const val KEY_CONVERSATIONS = "online_conversations"

    fun of(preferences: SharedPreferences, conversationId: String?): ChatRoute =
        if (conversationId != null && conversationId in online(preferences)) ChatRoute.ONLINE else ChatRoute.ON_DEVICE

    fun of(context: Context, conversationId: String?): ChatRoute = of(ModelPrefsStore.prefs(context), conversationId)

    fun set(context: Context, conversationId: String, route: ChatRoute) = set(ModelPrefsStore.prefs(context), conversationId, route)

    fun set(preferences: SharedPreferences, conversationId: String, route: ChatRoute) {
        val ids = online(preferences).toMutableSet()
        if (route == ChatRoute.ONLINE) ids += conversationId else ids -= conversationId
        preferences.edit().putStringSet(KEY_CONVERSATIONS, ids).apply()
    }

    fun online(preferences: SharedPreferences): Set<String> =
        preferences.getStringSet(KEY_CONVERSATIONS, emptySet()).orEmpty().toSet()
}
