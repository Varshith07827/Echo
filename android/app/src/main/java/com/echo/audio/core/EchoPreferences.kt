package com.echo.audio.core

import android.content.Context
import com.echo.audio.ui.theme.EchoAccent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persisted user settings.
 *
 * SharedPreferences rather than DataStore: Echo stores exactly one enum. The
 * value is read once at construction and cached in memory, so the criticism
 * that usually justifies DataStore — blocking disk reads on the main thread —
 * does not apply here, and DataStore would add a dependency and a coroutine
 * boundary for a single write per user per year.
 */
class EchoPreferences(context: Context) {

    private companion object {
        const val FILE_NAME = "echo_settings"
        const val KEY_ACCENT = "accent"
    }

    private val prefs = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    private val _accent = MutableStateFlow(readAccent())
    val accent: StateFlow<EchoAccent> = _accent.asStateFlow()

    fun setAccent(accent: EchoAccent) {
        _accent.value = accent
        prefs.edit().putString(KEY_ACCENT, accent.name).apply()
    }

    private fun readAccent(): EchoAccent {
        val stored = prefs.getString(KEY_ACCENT, null) ?: return EchoAccent.Red
        // A stored name can go stale if the enum is ever renamed; fall back
        // rather than crashing on startup.
        return EchoAccent.entries.firstOrNull { it.name == stored } ?: EchoAccent.Red
    }
}
