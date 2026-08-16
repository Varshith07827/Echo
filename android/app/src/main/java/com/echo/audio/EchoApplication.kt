package com.echo.audio

import android.app.Application
import com.echo.audio.di.EchoContainer

/**
 * Application entry point, and the owner of the process-scoped dependency
 * container.
 */
class EchoApplication : Application() {

    lateinit var container: EchoContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = EchoContainer(applicationContext)
    }
}
