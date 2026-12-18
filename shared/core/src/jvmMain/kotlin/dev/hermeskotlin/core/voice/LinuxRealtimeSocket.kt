package dev.hermeskotlin.core.voice

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** What a realtime socket reports. Text arrives in order on one thread; the end can come from another. */
internal interface LinuxRealtimeSocketListener {
    fun opened()
    fun text(text: String)
    /** A binary frame, which the protocol doesn't use. */
    fun binary()
    /** The server closed the socket. */
    fun closed(code: Int, reason: String)
    /** The connection failed; [status] is the HTTP status when the server refused the upgrade. */
    fun failed(failure: Throwable, status: Int?)
}

internal interface LinuxRealtimeSocket {
    /** Queues a text frame; false once the socket is closing, or when its 16 MiB outgoing buffer is full (OkHttp then closes it). */
    fun send(text: String): Boolean
    fun close(code: Int, reason: String)
    fun cancel()
}

internal fun interface LinuxRealtimeSockets {
    fun open(url: String, protocols: List<String>, listener: LinuxRealtimeSocketListener): LinuxRealtimeSocket
}

/**
 * OkHttp's WebSocket. The socket goes to the voice service, not the gateway, so it has its own client: no gateway
 * cookies, Access or sign-in tokens, and no redirects, which would carry the token's subprotocol header elsewhere.
 * Pings find a connection that died quietly (a suspended laptop, a dropped Wi-Fi) while the call is muted.
 */
internal object LinuxRealtimeOkHttpSockets : LinuxRealtimeSockets {
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    override fun open(url: String, protocols: List<String>, listener: LinuxRealtimeSocketListener): LinuxRealtimeSocket {
        val request = Request.Builder().url(url).header("Sec-WebSocket-Protocol", protocols.joinToString(", ")).build()
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = listener.opened()
            override fun onMessage(webSocket: WebSocket, text: String) = listener.text(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = listener.binary()
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // Answer the server's close so the connection is released.
                try { webSocket.close(1000, null) } catch (_: IllegalArgumentException) { webSocket.cancel() }
                listener.closed(code, reason)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.closed(code, reason)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = listener.failed(t, response?.code)
        })
        return object : LinuxRealtimeSocket {
            override fun send(text: String) = socket.send(text)
            override fun close(code: Int, reason: String) { socket.close(code, reason) }
            override fun cancel() = socket.cancel()
        }
    }
}

// RFC 7230 token characters: what a subprotocol may hold, and what a browser's WebSocket accepts.
private val SUBPROTOCOL = Regex("""[A-Za-z0-9!#$%&'*+.^_`|~-]+""")

/**
 * Refuses subprotocols that couldn't go in the upgrade's header. One carries the token, and the HTTP client would
 * quote a bad header value in its error, so this says only that it isn't valid.
 */
internal fun checkLinuxRealtimeProtocols(protocols: List<String>) {
    require(protocols.isNotEmpty() && protocols.all(SUBPROTOCOL::matches)) { "The voice service's token isn't valid." }
}
