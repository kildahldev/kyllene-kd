package dev.hermeskotlin.core.voice

import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

/** A server event, the parts the call itself acts on. [audio] is the base64 of an audio delta. */
internal class LinuxRealtimeEvent(val type: String, val responseId: String?, val audio: String?)

/** The OpenAI Realtime events the call reads and writes itself; everything else is the caller's. */
internal object LinuxRealtimeWire {
    /** An empty append: keeps a muted call's socket from closing for idleness, and adds no audio. */
    const val KEEP_ALIVE = """{"type":"input_audio_buffer.append","audio":""}"""

    // RFC 7230 token characters: what a subprotocol may hold, and what a browser's WebSocket accepts.
    private val TOKEN = Regex("""[A-Za-z0-9!#$%&'*+.^_`|~-]+""")

    /**
     * The subprotocols that carry the short-lived [token]: a header, never the URL. A token that couldn't be one is
     * refused here, as the HTTP client would otherwise quote it in its error.
     */
    fun protocols(token: String): List<String> {
        require(TOKEN.matches(token)) { "The voice service's token isn't valid." }
        return listOf("realtime", "openai-insecure-api-key.$token")
    }

    /** `input_audio_buffer.append` for 24 kHz mono PCM16. */
    fun append(pcm: ByteArray): String =
        // Base64 needs no escaping in a JSON string.
        """{"type":"input_audio_buffer.append","audio":"${Base64.getEncoder().encodeToString(pcm)}"}"""

    /** Reads a server event; null for garbage or an event without a type. */
    fun parse(text: String): LinuxRealtimeEvent? {
        val event = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: IllegalArgumentException) { null }
            ?: return null
        fun string(key: String) = (event[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val type = string("type") ?: return null
        // `response.created` carries its id in `response`; the events of a response carry `response_id`.
        val response = (event["response"] as? JsonObject)?.get("id")?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.content
        // GA names the delta's audio `delta`; the beta event `response.audio.delta` may carry `audio`.
        return LinuxRealtimeEvent(type, string("response_id") ?: response, string("delta") ?: string("audio"))
    }

    /** The PCM in an audio delta; null when it isn't base64. */
    fun audio(base64: String): ByteArray? = try { Base64.getDecoder().decode(base64) } catch (_: IllegalArgumentException) { null }
}
