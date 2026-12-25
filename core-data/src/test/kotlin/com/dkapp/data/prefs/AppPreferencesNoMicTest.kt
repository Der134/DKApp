package com.dkapp.data.prefs

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPreferencesNoMicTest {

    @Test
    fun `fresh install with forceDisableAutoStartRecording defaults to false and stays locked off`() {
        val fakePrefs = InMemorySharedPreferences()
        val prefs = AppPreferences(fakePrefs, forceDisableAutoStartRecording = true)

        assertTrue(prefs.isAutoStartRecordingLockedOff)
        assertFalse(prefs.current().autoStartRecording)

        prefs.setAutoStartRecording(true)
        assertFalse(prefs.current().autoStartRecording)
        assertFalse(fakePrefs.getBoolean("auto_start_recording", true))
    }

    @Test
    fun `legacy persisted auto_start_recording true is overridden when locked off`() {
        val fakePrefs = InMemorySharedPreferences(mutableMapOf("auto_start_recording" to true))
        val prefs = AppPreferences(fakePrefs, forceDisableAutoStartRecording = true)

        assertTrue(prefs.isAutoStartRecordingLockedOff)
        assertFalse(prefs.current().autoStartRecording)
        assertFalse(prefs.settings.value.autoStartRecording)

        prefs.setAutoStartRecording(true)
        assertFalse(prefs.current().autoStartRecording)
        assertEquals(false, fakePrefs.data["auto_start_recording"])
    }

    @Test
    fun `normal build preserves default true and toggles cleanly`() {
        val fakePrefs = InMemorySharedPreferences()
        val prefs = AppPreferences(fakePrefs, forceDisableAutoStartRecording = false)

        assertFalse(prefs.isAutoStartRecordingLockedOff)
        assertTrue(prefs.current().autoStartRecording)

        prefs.setAutoStartRecording(false)
        assertFalse(prefs.current().autoStartRecording)

        prefs.setAutoStartRecording(true)
        assertTrue(prefs.current().autoStartRecording)
    }

    private class InMemorySharedPreferences(
        val data: MutableMap<String, Any?> = mutableMapOf()
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl(data)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private class EditorImpl(private val backing: MutableMap<String, Any?>) : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = REMOVED }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) backing.clear()
                for ((k, v) in pending) {
                    if (v === REMOVED) backing.remove(k) else backing[k] = v
                }
                pending.clear()
                clearAll = false
            }
            private companion object {
                val REMOVED = Any()
            }
        }
    }
}
