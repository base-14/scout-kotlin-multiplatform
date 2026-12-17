package io.base14.scout.android.internal

import android.content.Context
import io.base14.scout.core.platform.KeyValueStore

internal class AndroidKeyValueStore(
    context: Context,
    name: String = "scout_rum",
) : KeyValueStore {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(
        key: String,
        value: String,
    ) {
        prefs.edit().putString(key, value).apply()
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    override fun putStringDurable(
        key: String,
        value: String,
    ) {
        prefs.edit().putString(key, value).commit()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    override fun removeDurable(key: String) {
        prefs.edit().remove(key).commit()
    }
}
