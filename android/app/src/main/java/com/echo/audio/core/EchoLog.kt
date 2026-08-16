package com.echo.audio.core

import android.util.Log
import com.echo.audio.BuildConfig

/**
 * Thin logging facade.
 *
 * Exists so that (a) every log line carries a consistent `Echo/` tag prefix and
 * is greppable in logcat, and (b) verbose/debug logging compiles out of release
 * builds instead of running string concatenation on the audio hot path.
 */
object EchoLog {

    private const val PREFIX = "Echo/"

    fun d(tag: String, message: () -> String) {
        if (BuildConfig.DEBUG) Log.d(PREFIX + tag, message())
    }

    fun i(tag: String, message: String) = Log.i(PREFIX + tag, message)

    fun w(tag: String, message: String, error: Throwable? = null) =
        Log.w(PREFIX + tag, message, error)

    fun e(tag: String, message: String, error: Throwable? = null) =
        Log.e(PREFIX + tag, message, error)
}
