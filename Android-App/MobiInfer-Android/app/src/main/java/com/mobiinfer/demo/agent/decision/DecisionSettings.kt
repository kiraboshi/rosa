package com.mobiinfer.demo.agent.decision

import android.content.SharedPreferences

/**
 * How rules are judged: which classifier a rule uses when it says nothing of
 * its own, and which model OpenRouter is asked. Read before every verdict, so
 * a change applies to the next one.
 */
data class DecisionSettings(
    val classifier: String = DecisionStore.OPENROUTER,
    val model: String = DEFAULT_MODEL,
) {
    fun save(preferences: SharedPreferences) {
        preferences.edit()
            .putString(KEY_CLASSIFIER, classifier)
            .putString(KEY_MODEL, model.trim())
            .apply()
    }

    companion object {
        const val KEY_CLASSIFIER = "decision_classifier"
        const val KEY_MODEL = "decision_model"
        const val KEY_API_KEY = "openrouter_api_key"

        /**
         * A model OpenRouter serves free of charge that answers in a JSON
         * schema. Any other id of theirs can be saved in its place; the
         * classifier asks for the schema either way.
         */
        const val DEFAULT_MODEL = "google/gemma-4-31b-it:free"

        fun from(preferences: SharedPreferences): DecisionSettings = DecisionSettings(
            classifier = preferences.getString(KEY_CLASSIFIER, null)?.trim()?.takeIf { it in DecisionStore.CLASSIFIERS } ?: DecisionStore.OPENROUTER,
            model = preferences.getString(KEY_MODEL, "")?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_MODEL,
        )
    }
}
