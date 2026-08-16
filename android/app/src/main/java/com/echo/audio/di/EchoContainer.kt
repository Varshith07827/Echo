package com.echo.audio.di

import android.content.Context
import android.os.Build
import com.echo.audio.audio.PlaybackCaptureSource
import com.echo.audio.core.EchoPreferences
import com.echo.audio.streaming.StreamingEngine

/**
 * Manual dependency container.
 *
 * Echo has exactly one long-lived collaborator graph and one process-scoped
 * singleton. A DI framework would add an annotation processor, a build-time code
 * generation step and a compile-time cost to solve a problem this app does not
 * have. A plain container keeps the wiring explicit and readable in one screen,
 * and swapping a fake capture source in tests is a constructor argument rather
 * than a module override.
 */
class EchoContainer(private val appContext: Context) {

    /** Human-readable device name, shown to the browser in `hello`. */
    val deviceName: String = buildDeviceName()

    val preferences: EchoPreferences by lazy { EchoPreferences(appContext) }

    /**
     * Process-scoped so the stream survives Activity recreation and the service
     * being restarted. See the class docs on [StreamingEngine].
     */
    val streamingEngine: StreamingEngine by lazy {
        StreamingEngine(
            appContext = appContext,
            serverName = deviceName,
            captureSourceFactory = { projection -> PlaybackCaptureSource(projection) },
        )
    }

    /**
     * A readable device name for the browser UI.
     *
     * Android exposes no "marketing name" API, so [Build.MODEL] is the best
     * available. Some vendors already include the brand in MODEL ("Nothing
     * Phone (3a)") while others do not ("SM-S911B"), so the manufacturer is
     * prepended only when it is not already there — avoiding both "Nothing
     * Nothing Phone (3a)" and a bare, unidentifiable model code.
     */
    private fun buildDeviceName(): String {
        val model = Build.MODEL.orEmpty().trim()
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()

        return when {
            model.isEmpty() -> manufacturer.ifEmpty { "Android device" }
            model.startsWith(manufacturer, ignoreCase = true) -> model
            manufacturer.isEmpty() -> model
            else -> "${manufacturer.replaceFirstChar(Char::uppercase)} $model"
        }
    }
}
