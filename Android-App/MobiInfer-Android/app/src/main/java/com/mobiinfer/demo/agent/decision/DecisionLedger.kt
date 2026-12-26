package com.mobiinfer.demo.agent.decision

import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date

/**
 * What the engine remembers between events: which rules are switched on,
 * and how much it did. Kept in the app's own preferences, so a day's count
 * survives the process, which on this phone is often gone by the next event.
 *
 * [today] names the day; the count of calls starts again when it changes.
 */
class DecisionLedger(
    private val prefs: SharedPreferences,
    private val today: () -> String = { SimpleDateFormat("yyyy-MM-dd").format(Date()) },
) {
    /** True when the user switched [name] on. A rule nobody switched on does nothing. */
    fun isEnabled(name: String): Boolean = name in prefs.getStringSet(KEY_ON, emptySet()).orEmpty()

    fun setEnabled(name: String, on: Boolean) {
        val names = prefs.getStringSet(KEY_ON, emptySet()).orEmpty().toMutableSet()
        if (on) names += name else names -= name
        prefs.edit().putStringSet(KEY_ON, names).apply()
    }

    /** Everything kept about [name], for a rule that is gone. */
    fun forget(name: String) {
        setEnabled(name, false)
        prefs.edit().remove(firedKey(name)).remove(countKey(name)).apply()
    }

    /** Calls to a model off the phone today. */
    fun remoteCalls(): Int = if (prefs.getString(KEY_DAY, null) == today()) prefs.getInt(KEY_CALLS, 0) else 0

    fun noteRemoteCall() {
        val day = today()
        val calls = if (prefs.getString(KEY_DAY, null) == day) prefs.getInt(KEY_CALLS, 0) else 0
        prefs.edit().putString(KEY_DAY, day).putInt(KEY_CALLS, calls + 1).apply()
    }

    /** When [name] last acted, in milliseconds since the epoch; null when it never did. */
    fun lastFired(name: String): Long? = prefs.getLong(firedKey(name), 0L).takeIf { it > 0L }

    fun timesFired(name: String): Int = prefs.getInt(countKey(name), 0)

    fun noteFired(name: String, time: Long) {
        prefs.edit().putLong(firedKey(name), time).putInt(countKey(name), timesFired(name) + 1).apply()
    }

    private companion object {
        const val KEY_ON = "decision_on"
        const val KEY_DAY = "decision_calls_day"
        const val KEY_CALLS = "decision_calls"
        const val FIRED = "decision_fired_"
        const val COUNT = "decision_fired_count_"
        fun firedKey(name: String) = FIRED + name
        fun countKey(name: String) = COUNT + name
    }
}
