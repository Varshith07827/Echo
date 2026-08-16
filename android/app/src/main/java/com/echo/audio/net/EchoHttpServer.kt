package com.echo.audio.net

import com.echo.audio.core.EchoConfig
import com.echo.audio.core.EchoLog
import com.echo.audio.protocol.ControlMessage
import com.echo.audio.protocol.PayloadCodec
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.request.userAgent
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.time.Duration.Companion.seconds

/**
 * The embedded HTTP + WebSocket server. The phone is the server; the Mac only
 * ever runs a browser.
 *
 * Ktor's CIO engine is used rather than Netty or OkHttp's server: CIO is pure
 * Kotlin with no JVM-server dependencies that misbehave on Android, it is
 * coroutine-native so it shares the app's dispatchers, and it is the smallest
 * of the three once shrunk.
 */
class EchoHttpServer(
    private val webAssets: WebAssets,
    private val registry: ClientRegistry,
    private val serverName: String,
    private val onClientsChanged: () -> Unit,
    /**
     * Codecs the server can produce *right now*. Supplied as a lambda rather
     * than a fixed set because Opus availability is only known once the encoder
     * has started, and it can disappear mid-stream if the platform reclaims the
     * codec.
     */
    private val availableCodecs: () -> Set<PayloadCodec>,
    /** The Identification Header to hand Opus clients; null until primed. */
    private val opusHead: () -> ByteArray?,
) {

    private companion object {
        const val TAG = "Server"
        const val STOP_GRACE_MS = 300L
        const val STOP_TIMEOUT_MS = 1_000L
    }

    private var engine: io.ktor.server.engine.EmbeddedServer<*, *>? = null

    /** Wall-clock origin used for the `serverTimeMs` field in pongs. */
    private val startedAtMs = System.currentTimeMillis()

    val isRunning: Boolean get() = engine != null

    /**
     * Binds the port and starts serving. Throws if the port is already taken,
     * which the caller surfaces to the UI rather than retrying silently.
     */
    fun start() {
        if (engine != null) return

        // host 0.0.0.0 so the phone answers on Wi-Fi, hotspot and USB tethering
        // alike. See docs/LIMITATIONS.md for the security consequences.
        val server = embeddedServer(CIO, port = EchoConfig.HTTP_PORT, host = "0.0.0.0") {
            install(WebSockets) {
                // A 15 s keepalive detects a Mac that slept or dropped off Wi-Fi
                // without waiting for a TCP timeout, so the phone's client list
                // stays honest.
                pingPeriodMillis = 15.seconds.inWholeMilliseconds
                timeoutMillis = 15.seconds.inWholeMilliseconds
                // Audio frames are ~3.8 KB; this is generous headroom that still
                // rejects anything absurd.
                maxFrameSize = 64L * 1024
            }

            routing {
                get("/health") { call.respondHealth() }
                webSocket(EchoConfig.WEBSOCKET_PATH) { serveAudioSocket() }
                get("/{path...}") { call.respondAsset() }
            }
        }

        server.start(wait = false)
        engine = server
        EchoLog.i(TAG, "Listening on 0.0.0.0:${EchoConfig.HTTP_PORT}")
    }

    fun stop() {
        val server = engine ?: return
        engine = null

        registry.broadcastBye(ControlMessage.ByeReason.SERVER_SHUTDOWN)
        registry.clear()
        server.stop(STOP_GRACE_MS, STOP_TIMEOUT_MS)
        EchoLog.i(TAG, "Stopped")
    }

    // ---------------------------------------------------------------- routes

    private suspend fun io.ktor.server.application.ApplicationCall.respondHealth() {
        val body = JSONObject()
            .put("service", "echo")
            .put("protocolVersion", com.echo.audio.protocol.AudioPacket.VERSION)
            .put("serverName", serverName)
            .put("codecs", availableCodecs().joinToString(",") { it.token })
            .put("clients", registry.clientCount)
            .put("uptimeMs", System.currentTimeMillis() - startedAtMs)
            .toString()
        respondText(body, ContentType.Application.Json)
    }

    private suspend fun io.ktor.server.application.ApplicationCall.respondAsset() {
        val requestPath = parameters.getAll("path")?.joinToString("/").orEmpty()
        val resource = webAssets.load(requestPath)

        if (resource == null) {
            respondText("Not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
            return
        }

        // The client is regenerated on every install and served from a device on
        // the local network; caching it would only make a reinstalled or updated
        // Echo serve a stale client to an already-open tab.
        response.header(HttpHeaders.CacheControl, "no-store")
        respondBytes(resource.bytes, ContentType.parse(resource.contentType))
    }

    // ------------------------------------------------------------- websocket

    private suspend fun io.ktor.server.websocket.DefaultWebSocketServerSession.serveAudioSocket() {
        val remoteAddress = call.request.origin.remoteAddress
        val userAgent = call.request.userAgent()

        // Negotiated from the query string before anything is sent, because
        // `hello` must already state the format. See PROTOCOL.md §3.3.
        val codec = PayloadCodec.negotiate(
            header = call.request.queryParameters["codecs"],
            available = availableCodecs(),
        )
        EchoLog.i(TAG, "Client $remoteAddress negotiated ${codec.token}")

        val session = registry.register(remoteAddress, codec) { newSession ->
            // Enqueued before the session is visible to broadcasts, so `hello`
            // is guaranteed to be the first frame this client receives.
            newSession.enqueueControl(
                ControlMessage.hello(
                    serverName = serverName,
                    codec = codec,
                    opusHead = opusHead(),
                ),
            )
            newSession.describeAs(userAgent?.let(::deriveClientName))
        }
        onClientsChanged()

        // One writer coroutine per client. Keeping the writer separate from the
        // reader means a client that never sends control messages still drains
        // its audio queue, and a slow socket back-pressures only this coroutine.
        val writer = launch {
            try {
                for (item in session.outboundFrames) {
                    when (item) {
                        is OutboundFrame.Audio -> send(Frame.Binary(true, item.bytes))
                        is OutboundFrame.Control -> send(Frame.Text(item.json))
                    }
                }
            } catch (_: CancellationException) {
                // Normal shutdown path.
            } catch (error: Exception) {
                EchoLog.d(TAG) { "Writer for $remoteAddress ended: ${error.message}" }
            }
        }

        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                handleControlFrame(session, frame.readText())
            }
        } catch (_: CancellationException) {
            // Client went away mid-read; treated the same as a clean close.
        } catch (error: Exception) {
            EchoLog.d(TAG) { "Reader for $remoteAddress ended: ${error.message}" }
        } finally {
            writer.cancel()
            registry.unregister(session)
            onClientsChanged()
            runCatching { close(CloseReason(CloseReason.Codes.NORMAL, "bye")) }
        }
    }

    private fun handleControlFrame(session: ClientSession, raw: String) {
        when (val message = ControlMessage.parse(raw)) {
            is ControlMessage.Inbound.Ping -> {
                session.recordClientReport(message.reportedLatencyMs, message.bufferMs)
                session.enqueueControl(
                    ControlMessage.pong(
                        clientTimeMs = message.clientTimeMs,
                        serverTimeMs = System.currentTimeMillis() - startedAtMs,
                    ),
                )
                onClientsChanged()
            }

            is ControlMessage.Inbound.SetQuality -> {
                session.recordQualityRequest(message.preset, message.opusBitrateBps)
                EchoLog.i(
                    TAG,
                    "Client ${session.remoteAddress} requested preset=${message.preset} " +
                        "bitrate=${session.requestedOpusBitrateBps}",
                )
                // The engine picks this up on its next stats tick; applying it
                // here would touch MediaCodec from a connection coroutine.
                onClientsChanged()
            }

            is ControlMessage.Inbound.ClientInfo -> {
                session.describeAs(message.name ?: message.userAgent?.let(::deriveClientName))
                onClientsChanged()
            }

            // Unknown types are ignored by design so a newer client stays
            // compatible with this server. See PROTOCOL.md §4.
            ControlMessage.Inbound.Unknown -> Unit
        }
    }

    /**
     * Best-effort friendly name from a User-Agent string, used until (or
     * unless) the client sends an explicit `clientInfo`.
     */
    private fun deriveClientName(userAgent: String): String = when {
        userAgent.contains("Macintosh") && userAgent.contains("Safari") &&
            !userAgent.contains("Chrome") -> "Mac · Safari"
        userAgent.contains("Macintosh") && userAgent.contains("Edg/") -> "Mac · Edge"
        userAgent.contains("Macintosh") && userAgent.contains("Chrome") -> "Mac · Chrome"
        userAgent.contains("Macintosh") -> "Mac"
        userAgent.contains("Windows") -> "Windows PC"
        userAgent.contains("Linux") -> "Linux PC"
        else -> "Browser"
    }
}
