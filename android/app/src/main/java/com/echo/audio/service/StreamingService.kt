package com.echo.audio.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import com.echo.audio.EchoApplication
import com.echo.audio.core.EchoLog
import com.echo.audio.streaming.StreamingStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * Keeps the process alive while audio is captured, and owns the MediaProjection
 * foreground-service type the platform requires for playback capture.
 *
 * The service is intentionally thin: it holds no audio state of its own and
 * makes no decisions about the stream. All of that lives in
 * [com.echo.audio.streaming.StreamingEngine], which outlives any single service
 * instance. The service's whole job is the Android contract — start foreground
 * promptly, hold the projection type, expose Stop, and shut down when the engine
 * says the stream has ended.
 *
 * It is a started (not bound) service. Binding would require a Binder, a
 * connection lifecycle and death handling in the UI, all to reach state the
 * ViewModel can already observe directly from the singleton engine.
 */
class StreamingService : Service() {

    companion object {
        const val ACTION_START = "com.echo.audio.action.START"
        const val ACTION_STOP = "com.echo.audio.action.STOP"

        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"
        private const val TAG = "Service"

        /**
         * Builds the intent that starts capture.
         *
         * The projection consent result must be forwarded verbatim: a
         * MediaProjection token is single-use and cannot be recreated from
         * anywhere but the Activity result that produced it.
         */
        fun startIntent(context: Context, resultCode: Int, resultData: Intent): Intent =
            Intent(context, StreamingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
    }

    private val engine by lazy { (application as EchoApplication).container.streamingEngine }
    private val notifications by lazy { EchoNotifications(this) }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.ensureChannel()
        observeEngine()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> handleStop()
            else -> {
                EchoLog.w(TAG, "Started with no action; stopping")
                stopSelfCleanly()
            }
        }

        // NOT_STICKY: a MediaProjection token dies with the process, so a
        // system-restarted service could never resume capture. Restarting it
        // would only produce a notification for a stream that cannot exist.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    // --------------------------------------------------------------- actions

    private fun handleStart(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, android.app.Activity.RESULT_CANCELED)
        val resultData = intent.projectionResultData()

        if (resultData == null || (resultCode != android.app.Activity.RESULT_OK)) {
            EchoLog.w(TAG, "Start requested without a valid projection result")
            stopSelfCleanly()
            return
        }

        // Foreground status must be established *before* the MediaProjection is
        // obtained: from Android 10 the platform requires a running
        // mediaProjection-typed foreground service, and from Android 14 it
        // throws SecurityException if the type is missing. Posting the
        // notification first also satisfies the 5-second ANR window regardless
        // of how long the projection and server take to come up.
        startInForeground()

        val projection = obtainProjection(resultCode, resultData)
        if (projection == null) {
            stopSelfCleanly()
            return
        }

        // When the user revokes consent from the system UI, the engine tells us
        // and the service must follow it down; otherwise the notification would
        // outlive the stream.
        engine.onProjectionRevoked = { handleStop() }
        engine.start(projection)
    }

    private fun handleStop() {
        engine.onProjectionRevoked = null
        engine.stop()
        stopSelfCleanly()
    }

    private fun stopSelfCleanly() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // -------------------------------------------------------------- plumbing

    /**
     * Reads the forwarded projection consent result.
     *
     * The type-safe `getParcelableExtra(name, Class)` overload only exists from
     * Android 13, while Echo supports Android 10. Calling it unconditionally
     * compiles cleanly and then throws `NoSuchMethodError` on every device
     * below 13 — so the deprecated overload is still required there.
     */
    @Suppress("DEPRECATION")
    private fun Intent.projectionResultData(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            getParcelableExtra(EXTRA_RESULT_DATA)
        }

    private fun obtainProjection(resultCode: Int, resultData: Intent): MediaProjection? {
        val manager = getSystemService(MediaProjectionManager::class.java)
        return runCatching { manager.getMediaProjection(resultCode, resultData) }
            .onFailure { EchoLog.e(TAG, "Could not obtain MediaProjection", it) }
            .getOrNull()
    }

    private fun startInForeground() {
        // The typed overload is unconditional: minSdk is 29, and the
        // mediaProjection type is mandatory for playback capture from Android 14.
        startForeground(
            EchoNotifications.NOTIFICATION_ID,
            notifications.build(address = null, clientCount = 0),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
    }

    /**
     * Mirrors engine state into the notification, and follows the engine down
     * when the stream ends for any reason — user action, capture failure, or
     * revoked consent. Making the engine the single source of truth here means
     * there is exactly one path that ends a stream.
     */
    private fun observeEngine() {
        // onCreate runs before onStartCommand, so the first value observed here
        // is always the engine's initial Idle state. Acting on it would stop the
        // service before it ever handled ACTION_START. Idle is therefore only
        // meaningful once a stream has actually been live.
        var sawStreaming = false

        combine(engine.state, engine.clients) { state, clients -> state to clients }
            .onEach { (state, clients) ->
                when (state.status) {
                    is StreamingStatus.Streaming -> {
                        sawStreaming = true
                        notifications.update(state.httpUrl, clients.size)
                    }

                    is StreamingStatus.Failed -> {
                        EchoLog.w(TAG, "Engine failed; stopping service")
                        stopSelfCleanly()
                    }

                    is StreamingStatus.Idle -> if (sawStreaming) stopSelfCleanly()

                    is StreamingStatus.Starting -> Unit
                }
            }
            .launchIn(serviceScope)
    }
}
