package dev.hermeskotlin.core.voice

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile

/**
 * The socket half of a [RealtimeCall] over Ktor's WebSocket client, for a platform to pair with its microphone and
 * speaker. [client] must carry none of the gateway's credentials (cookies, tokens): the socket goes to the vendor.
 * The subprotocols carry the vendor token, so nothing here logs them.
 */
class RealtimeSocket(private val client: HttpClient) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val incoming = Channel<String>(Channel.UNLIMITED)
    val events: ReceiveChannel<String> = incoming
    @Volatile private var session: DefaultClientWebSocketSession? = null
    @Volatile private var code: Int? = null
    @Volatile private var closed = false

    /** Opens the socket; throws when it can't within [timeoutMs]. */
    suspend fun connect(url: String, protocols: List<String>, timeoutMs: Long = CONNECT_TIMEOUT_MS) {
        val opened = try {
            withTimeout(timeoutMs) {
                client.webSocketSession(url) { header(HttpHeaders.SecWebSocketProtocol, protocols.joinToString(", ")) }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw IllegalStateException("ElevenLabs didn't answer the call in time.", e)
        }
        if (closed) {
            scope.launch { runCatching { opened.close() } }
            return
        }
        session = opened
        scope.launch {
            try {
                for (frame in opened.incoming) {
                    if (frame is Frame.Text) incoming.trySend(frame.readText())
                }
            } catch (_: Exception) {
                // A dropped socket ends the events like a closed one; its code says which.
            }
            code = runCatching { opened.closeReason.await()?.code?.toInt() }.getOrNull()
            incoming.close()
        }
    }

    /** The close code, once [events] has closed; null when the socket dropped without one. */
    fun closeCode(): Int? = code

    /** Sends a text frame; false when the socket isn't open. */
    fun send(text: String): Boolean {
        val open = session ?: return false
        if (closed) return false
        return open.outgoing.trySend(Frame.Text(text)).isSuccess
    }

    fun close() {
        if (closed) return
        closed = true
        val open = session
        incoming.close()
        // Our own hangup: a clean close, then the scope goes.
        scope.launch {
            runCatching { open?.close(CloseReason(CloseReason.Codes.NORMAL, "closed")) }
            scope.cancel()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000L
    }
}
