package com.zlink.android.shell

import android.content.Context

object ShellPrefs {
    const val LEVEL_OFF = 0
    const val LEVEL_BALANCED = 1
    const val LEVEL_AGGRESSIVE = 2

    private const val FILE = "zlink_shell"
    private const val KEY_URL = "last_url"
    private const val KEY_LEVEL = "keep_alive_level"

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun lastUrl(context: Context): String? =
        prefs(context).getString(KEY_URL, null)?.takeIf { it.isNotBlank() }

    fun setLastUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_URL, url).apply()
    }

    fun keepAliveLevel(context: Context): Int =
        prefs(context).getInt(KEY_LEVEL, LEVEL_OFF)

    fun setKeepAliveLevel(context: Context, level: Int) {
        prefs(context).edit().putInt(KEY_LEVEL, level).apply()
    }
}
