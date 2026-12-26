package com.mobiinfer.demo.agent.device

import android.content.SharedPreferences

/** Preferences held in memory, for tests of code that keeps decisions. */
internal class FakePreferences : SharedPreferences {
    private val data = HashMap<String, Any?>()

    private val editor = object : SharedPreferences.Editor {
        private val pending = HashMap<String, Any?>()
        private val removals = HashSet<String>()

        override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
        override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
        override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
        override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
        override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
        override fun remove(key: String?) = apply { if (key != null) removals += key }
        override fun clear() = apply { removals += data.keys }
        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            for (key in removals) data.remove(key)
            data.putAll(pending)
            pending.clear()
            removals.clear()
        }
    }

    override fun getAll(): MutableMap<String, *> = HashMap(data)
    override fun getString(key: String?, defValue: String?): String? = if (key != null && data.containsKey(key)) data[key] as? String else defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        if (key != null && data.containsKey(key)) data[key] as? MutableSet<String> else defValues
    override fun getInt(key: String?, defValue: Int): Int = if (key != null && data.containsKey(key)) data[key] as? Int ?: defValue else defValue
    override fun getLong(key: String?, defValue: Long): Long = if (key != null && data.containsKey(key)) data[key] as? Long ?: defValue else defValue
    override fun getFloat(key: String?, defValue: Float): Float = if (key != null && data.containsKey(key)) data[key] as? Float ?: defValue else defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = if (key != null && data.containsKey(key)) data[key] as? Boolean ?: defValue else defValue
    override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
    override fun edit(): SharedPreferences.Editor = editor
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
}
