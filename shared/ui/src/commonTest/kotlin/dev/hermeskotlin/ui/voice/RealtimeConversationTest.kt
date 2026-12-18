package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.LiveCall
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.RealtimeCall
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceRecorder
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A voice chat on ElevenLabs Realtime: the gateway's grant, the vendor's socket, and Hermes turns from its tools. */
class RealtimeConversationTest {

    private val gateway = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private class Socket : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        val calls = MutableStateFlow<List<JsonObject>>(emptyList())
        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            calls.update { it + message }
            val result = when (message["method"]?.jsonPrimitive?.contentOrNull) {
                "session.create" -> """{"session_id":"rt9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}"""
                "prompt.submit" -> """{"status":"streaming"}"""
                else -> "{}"
            }
            inbound.trySend("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }

        override suspend fun close(code: Short, reason: String) = Unit

        fun event(type: String, payload: String = "{}") {
            inbound.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt9","payload":$payload}}""")
        }

        fun submits() = calls.value.filter { it["method"]?.jsonPrimitive?.contentOrNull == "prompt.submit" }
    }

    private class Device : RealtimeCall {
        val server = Channel<String>(Channel.UNLIMITED)
        override val events: ReceiveChannel<String> = server
        val sent = MutableStateFlow<List<JsonObject>>(emptyList())
        var url: String? = null
        var closed = false

        override suspend fun connect(url: String, protocols: List<String>, onMicFrame: (ByteArray) -> Unit) {
            this.url = url
        }

        override fun closeCode(): Int? = 1000

        override fun send(event: String): Boolean {
            sent.update { it + Json.parseToJsonElement(event).jsonObject }
            return true
        }

        override fun play(pcm: ByteArray) = Unit
        override fun flushPlayback() = Unit
        override fun playedMs() = 0L
        override fun speaking() = false
        override fun micLevel() = 0f
        override fun setMuted(muted: Boolean) = Unit

        override fun close() {
            closed = true
            server.close()
        }

        /** What the voice was told to say word for word, in order. */
        fun said() = notes().filter { "word for word" in it }.map { it.substringAfter("then stop: ").removeSuffix("</system>") }

        fun notes() = sent.value.filter { it["type"]?.jsonPrimitive?.contentOrNull == "conversation.item.create" && it["item"]!!.jsonObject["type"]!!.jsonPrimitive.content == "message" }
            .map { it["item"]!!.jsonObject["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content }
    }

    private object NoRecorder : VoiceRecorder {
        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit) =
            Recording(ByteArray(0), "audio/wav", heardSpeech = false)

        override fun finish() = Unit
    }

    private object Silent : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    private fun http(status: String, sessions: MutableList<String>) = createHttpClient(
        MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                "/api/audio/voice-live/status" -> respond(status, HttpStatusCode.OK, json)
                "/api/audio/voice-live/session" -> {
                    sessions += request.body.toByteArray().decodeToString()
                    respond(
                        """{"ok":true,"token":"tok","expires_at":1,"url":"wss://api.elevenlabs.io/v1/convai/realtime","model":"eleven_realtime_v1_mini","voice":"brian","session_update":{"type":"session.update","session":{"type":"realtime"}},"greeting":"","engine":"elevenlabs-live"}""",
                        HttpStatusCode.OK, json,
                    )
                }
                else -> respond("""{"ok":true}""", HttpStatusCode.OK, json)
            }
        },
        PersistentCookiesStorage(InMemoryKeyValueStore()),
    )

    private val elevenLabs = """{"ok":true,"selected":"elevenlabs-live","mode":"elevenlabs-live","available":true,"engines":{"elevenlabs-live":{"available":true}}}"""

    /** A phone that makes both calls; [webRtc] counts GPT-Live ones it was asked for. */
    private class Calls(val device: Device) : LiveCalls {
        var webRtc = 0

        override fun create(): LiveCall? {
            webRtc++
            return null
        }

        override fun createRealtime(): RealtimeCall = device
    }

    @Test
    fun askHermesIsAHermesTurnInThePersonsWordsAndTheReplyIsSaidAsItIs() = runTest {
        val sessions = mutableListOf<String>()
        val client = http(elevenLabs, sessions)
        val socket = Socket()
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val device = Device()
        val calls = Calls(device)
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, liveCalls = calls)

        voice.startChat(session, gateway, "work")
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        assertEquals("wss://api.elevenlabs.io/v1/convai/realtime", device.url)
        assertEquals(0, calls.webRtc)
        assertTrue(sessions.single().contains("\"engine\":\"elevenlabs-live\""), sessions.single())
        assertEquals("session.update", device.sent.value.first()["type"]!!.jsonPrimitive.content)

        device.server.send("""{"type":"session.updated"}""")
        device.server.send("""{"type":"input_audio_buffer.speech_started"}""")
        device.server.send("""{"type":"input_audio_buffer.speech_stopped"}""")
        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_1","transcript":"What's the weather in Chicago?"}""")
        device.server.send("""{"type":"response.created","response":{"id":"r1"}}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"ask_hermes","call_id":"chatcmpl-tool-1","arguments":"{\"request\": \"Weather in Chicago today\"}"}}""")

        socket.calls.first { socket.submits().isNotEmpty() }
        val submit = socket.submits().single()["params"]!!.jsonObject
        assertEquals("What's the weather in Chicago?", submit["text"]!!.jsonPrimitive.content)
        assertEquals("voice-live", submit["surface"]!!.jsonPrimitive.content)
        val context = submit["voice_context"]!!.jsonPrimitive.content
        assertTrue(context.startsWith("User: What's the weather in Chicago?"), context)
        assertTrue(context.endsWith("Voice assistant's restatement of the request: Weather in Chicago today"), context)

        device.server.send("""{"type":"response.done","response":{"id":"r1","status":"completed","output":[]}}""")
        socket.event("message.start")
        // The voice is told at once that Hermes started: no hold, since this voice has no acknowledgement of its own to cancel.
        device.sent.first { device.notes().any { "[Task status]" in it } }
        assertEquals(
            listOf("<system>[Task status] ${TaskStatusNotes.started(null)}</system>"),
            device.notes().filter { "[Task status]" in it },
        )
        socket.event("message.delta", """{"text":"It's **sunny** and 34 degrees. "}""")
        socket.event("message.complete", """{"text":"It's **sunny** and 34 degrees.","status":"complete"}""")
        device.sent.first { sent -> sent.any { it["type"]?.jsonPrimitive?.contentOrNull == "response.create" } }
        device.sent.first { device.notes().any { TaskStatusNotes.FINISHED in it } }
        assertEquals(listOf("<system>Say this to the user now, word for word, then stop: It's sunny and 34 degrees.</system>"), device.notes().filter { "Say this" in it })
        // A status note is context only: the one response asked for is the answer's.
        assertEquals(1, device.sent.value.count { it["type"]?.jsonPrimitive?.contentOrNull == "response.create" })

        voice.stopChat()
        voice.chat.first { it.phase == VoicePhase.Off }
        assertTrue(device.closed)
    }

    @Test
    fun cancelHermesStopsTheRunningTurn() = runTest {
        val client = http(elevenLabs, mutableListOf())
        val socket = Socket()
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val device = Device()
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, liveCalls = Calls(device))
        voice.startChat(session, gateway, "work")
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        device.server.send("""{"type":"session.updated"}""")
        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_1","transcript":"Find me a flight to Rome."}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"ask_hermes","call_id":"c1","arguments":"{\"request\": \"Flight to Rome\"}"}}""")
        socket.calls.first { socket.submits().isNotEmpty() }
        socket.event("message.start")
        session.state.first { it.running }

        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_2","transcript":"Never mind, stop that."}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"cancel_hermes","call_id":"c2","arguments":"{}"}}""")
        socket.calls.first { calls -> calls.any { it["method"]?.jsonPrimitive?.contentOrNull == "session.interrupt" } }
        // Not a new request, and the call goes on.
        assertEquals(1, socket.submits().size)
        assertFalse(device.closed)
        voice.stopChat()
    }

    @Test
    fun continueAfterACutInResumesHermesAnswerWithoutANewTurn() = runTest {
        val client = http(elevenLabs, mutableListOf())
        val socket = Socket()
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val device = Device()
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, liveCalls = Calls(device))
        voice.startChat(session, gateway, "work")
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        device.server.send("""{"type":"session.updated"}""")
        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_1","transcript":"Book me a table at Roma."}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"ask_hermes","call_id":"c1","arguments":"{\"request\": \"Table at Roma\"}"}}""")
        socket.calls.first { socket.submits().isNotEmpty() }
        socket.event("message.start")
        socket.event("message.delta", """{"text":"The table is booked for seven. They hold it for fifteen minutes."}""")
        socket.event("message.complete", """{"text":"The table is booked for seven. They hold it for fifteen minutes.","status":"complete"}""")
        device.sent.first { device.said().isNotEmpty() }
        val first = device.said().first()
        assertTrue(first.startsWith("The table is booked for seven."), first)

        // The person (or a sound) cuts in while it's said; the server cancels it.
        device.server.send("""{"type":"response.created","response":{"id":"r1"}}""")
        device.server.send("""{"type":"input_audio_buffer.speech_started"}""")
        device.server.send("""{"type":"response.done","response":{"id":"r1","status":"cancelled","output":[]}}""")
        device.server.send("""{"type":"input_audio_buffer.speech_stopped"}""")
        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_2","transcript":"Continue."}""")
        // The voice answers "continue" by handing it over.
        device.server.send("""{"type":"response.created","response":{"id":"auto"}}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"ask_hermes","call_id":"c2","arguments":"{\"request\": \"Continue the table booking\"}"}}""")
        device.server.send("""{"type":"response.done","response":{"id":"auto","status":"cancelled","output":[]}}""")
        // The cut sentence again, from its start; no second Hermes turn.
        device.sent.first { device.said().size >= 2 }
        assertEquals(first, device.said()[1])
        kotlinx.coroutines.delay(5_000)
        assertEquals(1, socket.submits().size)
        assertTrue(device.sent.value.any { it["type"]?.jsonPrimitive?.contentOrNull == "response.cancel" })
        voice.stopChat()
    }

    @Test
    fun withoutAWebSocketCallTheChainedChatTakesOver() = runTest {
        val client = http(elevenLabs, mutableListOf())
        val socket = Socket()
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        // A platform with GPT-Live only (the desktop, today): its LiveCalls has no createRealtime.
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope) { null }
        voice.startChat(session, gateway, "work")
        voice.chat.first { it.phase == VoicePhase.Listening && !it.live }
        voice.stopChat()
    }
}