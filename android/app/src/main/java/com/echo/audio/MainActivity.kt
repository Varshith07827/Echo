package com.echo.audio

import android.Manifest
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.echo.audio.service.StreamingService
import com.echo.audio.ui.home.EchoViewModel
import com.echo.audio.ui.home.HomeEvent
import com.echo.audio.ui.home.HomeScreen
import com.echo.audio.ui.theme.EchoTheme

/**
 * The app's only Activity.
 *
 * It owns exactly the things that require an Activity and nothing else: runtime
 * permission requests, the MediaProjection consent dialog, and the keep-screen-on
 * window flag. All of those need an `ActivityResultLauncher` or a `Window`, which
 * a ViewModel must never hold.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        setContent {
            val viewModel: EchoViewModel = viewModel()
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            val qrCode by viewModel.qrCode.collectAsStateWithLifecycle()

            EchoTheme(accent = state.accent) {
                var notice by remember { mutableStateOf<String?>(null) }

                val startStreaming = rememberStreamingStarter { notice = it }

                // The Start button asks the ViewModel, which asks the Activity:
                // the consent flow is Activity-only, but the decision to begin
                // belongs to the presenter.
                LaunchedEffect(Unit) {
                    viewModel.events.collect { event ->
                        when (event) {
                            HomeEvent.RequestProjection -> {
                                notice = null
                                startStreaming()
                            }
                        }
                    }
                }

                KeepScreenOn(enabled = state.streaming.isStreaming)

                HomeScreen(
                    state = state,
                    qrCode = qrCode,
                    onStart = viewModel::onStartRequested,
                    onStop = viewModel::onStopRequested,
                    onAccentSelected = viewModel::onAccentSelected,
                    notice = notice,
                )
            }
        }
    }
}

/**
 * Builds the "begin streaming" action: permissions first, then consent, then the
 * foreground service.
 *
 * The three steps are chained through launcher callbacks rather than run in
 * parallel because each is a precondition for the next — asking for projection
 * consent before RECORD_AUDIO is granted produces a token that
 * [android.media.AudioRecord] will immediately refuse.
 */
@Composable
private fun rememberStreamingStarter(onNotice: (String) -> Unit): () -> Unit {
    val context = LocalContext.current

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == android.app.Activity.RESULT_OK && (data != null)) {
            // startForegroundService, not startService: the app may already be
            // in the background by the time the consent dialog is dismissed.
            ContextCompat.startForegroundService(
                context,
                StreamingService.startIntent(context, result.resultCode, data),
            )
        } else {
            onNotice("Screen capture was declined. Echo needs it to read the audio other apps are playing.")
        }
    }

    val launchProjection = {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        when {
            grants[Manifest.permission.RECORD_AUDIO] == false ->
                onNotice(context.getString(R.string.permission_rationale_record_audio))

            // A denied notification permission is not fatal: the foreground
            // service still runs, the notification is simply not shown. Warn
            // and continue rather than blocking the whole feature.
            grants[Manifest.permission.POST_NOTIFICATIONS] == false -> {
                onNotice("Notifications are off, so Echo cannot show its Stop button in the shade.")
                launchProjection()
            }

            else -> launchProjection()
        }
    }

    // Returned directly rather than wrapped in `remember`: the launchers it
    // closes over are already remembered and stable, and caching the lambda
    // would only risk pinning a stale capture across recomposition.
    return {
        val missing = requiredPermissions().filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) !=
                PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) launchProjection() else permissionLauncher.launch(missing.toTypedArray())
    }
}

/** Runtime permissions Echo needs before it can start capture. */
private fun requiredPermissions(): List<String> = buildList {
    add(Manifest.permission.RECORD_AUDIO)
    // POST_NOTIFICATIONS became a runtime permission in Android 13.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}

/**
 * Holds the screen awake while streaming.
 *
 * Set on the View rather than via `WindowManager.LayoutParams` so it is scoped
 * to composition: when this leaves the tree — because streaming stopped or the
 * screen was replaced — the flag is cleared automatically and cannot leak into
 * the rest of the app's life.
 */
@Composable
private fun KeepScreenOn(enabled: Boolean) {
    val view = LocalView.current
    DisposableEffect(enabled) {
        view.keepScreenOn = enabled
        onDispose { view.keepScreenOn = false }
    }
}
