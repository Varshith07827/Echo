package com.echo.audio.ui.home

import android.app.Application
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.echo.audio.EchoApplication
import com.echo.audio.net.ConnectedClient
import com.echo.audio.streaming.StreamingState
import com.echo.audio.ui.theme.EchoAccent
import com.echo.audio.util.QrCodeGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything the home screen renders. */
data class HomeUiState(
    val streaming: StreamingState = StreamingState(),
    val clients: List<ConnectedClient> = emptyList(),
    val accent: EchoAccent = EchoAccent.Red,
) {
    val primaryClient: ConnectedClient? get() = clients.firstOrNull()
}

/**
 * One-shot instructions for the Activity.
 *
 * Requesting the projection and the notification permission both need an
 * `ActivityResultLauncher`, which only the Activity owns. Modelling them as
 * events — rather than as state — means they fire exactly once and are not
 * replayed after a configuration change, which would otherwise pop the consent
 * dialog again on every rotation.
 */
sealed interface HomeEvent {
    data object RequestProjection : HomeEvent
}

/**
 * Home screen presenter.
 *
 * The ViewModel deliberately owns no streaming state of its own: it projects the
 * process-scoped [com.echo.audio.streaming.StreamingEngine] into a UI shape. The
 * stream therefore survives rotation and backgrounding, and there is no state to
 * reconcile when the ViewModel is recreated.
 */
class EchoViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as EchoApplication).container
    private val engine = container.streamingEngine
    private val preferences = container.preferences

    private val _events = Channel<HomeEvent>(Channel.BUFFERED)
    val events: Flow<HomeEvent> = _events.receiveAsFlow()

    private val _qrCode = MutableStateFlow<ImageBitmap?>(null)

    /** QR image for the current address, regenerated only when the URL changes. */
    val qrCode: StateFlow<ImageBitmap?> = _qrCode

    val uiState: StateFlow<HomeUiState> = combine(
        engine.state,
        engine.clients,
        preferences.accent,
    ) { streaming, clients, accent ->
        HomeUiState(streaming = streaming, clients = clients, accent = accent)
    }.stateIn(
        scope = viewModelScope,
        // Keeps the flow alive briefly across configuration changes so rotating
        // does not tear down and rebuild the whole chain.
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState(),
    )

    init {
        observeAddressForQrCode()
    }

    /**
     * Called by the Start button. The ViewModel cannot request consent itself,
     * so it asks the Activity to.
     */
    fun onStartRequested() {
        if (engine.state.value.isStreaming || engine.state.value.isBusy) return
        viewModelScope.launch { _events.send(HomeEvent.RequestProjection) }
    }

    fun onStopRequested() {
        // Routed through the service, not straight to the engine: the service
        // must also tear down its notification and foreground status, and it
        // does that by following engine state. Going direct would leave it up.
        engine.stop()
    }

    fun onAccentSelected(accent: EchoAccent) = preferences.setAccent(accent)

    /**
     * Rebuilds the QR bitmap whenever the served URL changes.
     *
     * [distinctUntilChanged] is what makes this cheap: the engine republishes
     * state at 50 Hz as packet counters tick, but the URL changes at most once
     * per stream, so encoding runs once rather than fifty times a second.
     */
    private fun observeAddressForQrCode() {
        viewModelScope.launch {
            engine.state
                .map { it.httpUrl }
                .distinctUntilChanged()
                .collect { url ->
                    _qrCode.value = url?.let {
                        withContext(Dispatchers.Default) { QrCodeGenerator.encode(it) }
                    }
                }
        }
    }
}
