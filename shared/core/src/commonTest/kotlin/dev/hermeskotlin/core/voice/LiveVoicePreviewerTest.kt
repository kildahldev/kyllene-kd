package dev.hermeskotlin.core.voice

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalEncodingApi::class)
class LiveVoicePreviewerTest {

    private val url = GatewayUrl.parse("https://hermes.example.ts.net")

    /** The call's device side, played by the test: what was sent and played, and whether the microphone could be heard. */
    private class FakeDevice(private val micFrames: Int = 3) : RealtimeCall {
        val server = Channel<String>(Channel.UNLIMITED)
        override val events: ReceiveChannel<String> = server
        val sent = mutableListOf<JsonObject>()
        var played = 0
        var heardMs = 0L
        var closed = false
        var mutedAtConnect: Boolean? = null
        private var muted = false

        override suspend fun connect(url: String, protocols: List<String>, onMicFrame: (ByteArray) -> Unit) {
            mutedAtConnect = muted
            // A microphone that hears the room anyway: none of it may go out.
            repeat(micFrames) { onMicFrame(ByteArray(960) { 7 }) }
        }

        override fun closeCode(): Int? = null

        override fun send(event: String): Boolean {
            if (closed) return false
            sent += Json.parseToJsonElement(event).jsonObject
            return true
        }

        override fun play(pcm: ByteArray) {
            played += pcm.size
        }

        override fun flushPlayback() = Unit
        override fun playedMs() = heardMs
        override fun speaking() = false
        override fun micLevel() = 0f

        override fun setMuted(muted: Boolean) {
            this.muted = muted
        }

        override fun close() {
            closed = true
            server.close()
        }

        fun types() = sent.map { it["type"]!!.jsonPrimitive.content }
    }

    private val grant = """{"token":"tok","url":"wss://api.elevenlabs.io/v1/convai/realtime","greeting":"Hello there",
        "session_update":{"type":"session.update","session":{"type":"realtime","instructions":"Be brief.",
        "audio":{"input":{"format":{"type":"audio/pcm","rate":24000}},"output":{"format":{"type":"audio/pcm"},"voice":"brian"}},
        "tools":[{"type":"function","name":"ask_hermes"}]}}}"""

    private class Rig(val previewer: LiveVoicePreviewer, val devices: MutableList<FakeDevice>, val requests: MutableList<String>)

    private fun TestScope.rig(busy: () -> Boolean = { false }, answer: Pair<HttpStatusCode, String> = HttpStatusCode.OK to grant): Rig {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val requests = mutableListOf<String>()
        val engine = MockEngineConfig()
        engine.dispatcher = dispatcher
        engine.addHandler { request ->
            requests += "${request.url.encodedPath} ${request.body.toByteArray().decodeToString()}"
            respond(answer.second, answer.first, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val devices = mutableListOf<FakeDevice>()
        val calls = object : LiveCalls {
            override fun create(): LiveCall? = null
            override fun createRealtime(): RealtimeCall = FakeDevice().also { devices += it }
        }
        val previewer = LiveVoicePreviewer(AudioApi(createHttpClient(MockEngine(engine))), calls, backgroundScope, busy, dispatcher = dispatcher)
        return Rig(previewer, devices, requests)
    }

    private fun audioDelta(ms: Int) = """{"type":"response.output_audio.delta","item_id":"i1","content_index":0,"delta":"${Base64.encode(ByteArray(ms * 48))}"}"""

    @Test
    fun theSessionSpeaksInThePickedVoiceAndSaysTheSampleOnceInForce() = runTest {
        val rig = rig()
        rig.previewer.play(url, "rin", "JBFqnCBsd6RMkjVDRZzb")
        runCurrent()
        val device = rig.devices.single()
        // A plain session for the ElevenLabs engine, with nothing of any chat.
        assertEquals(1, rig.requests.size)
        assertTrue(rig.requests.single().startsWith("/api/audio/voice-live/session "))
        val body = Json.parseToJsonElement(rig.requests.single().substringAfter(' ')).jsonObject
        assertEquals("elevenlabs-live", body["engine"]!!.jsonPrimitive.content)
        assertEquals(0, body["history"]!!.jsonArray.size)

        val update = device.sent.single()
        assertEquals("session.update", update["type"]!!.jsonPrimitive.content)
        val session = update["session"]!!.jsonObject
        assertEquals("JBFqnCBsd6RMkjVDRZzb", session["audio"]!!.jsonObject["output"]!!.jsonObject["voice"]!!.jsonPrimitive.content)
        // The rest of the gateway's session stays as it built it.
        assertEquals("audio/pcm", session["audio"]!!.jsonObject["output"]!!.jsonObject["format"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("Be brief.", session["instructions"]!!.jsonPrimitive.content)

        device.server.send("""{"type":"session.updated"}""")
        runCurrent()
        assertEquals(listOf("session.update", "conversation.item.create", "response.create"), device.types())
        val note = device.sent[1]["item"]!!.jsonObject["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertEquals("<system>Say this to the user now, word for word, then stop: ${LiveVoicePreviewer.SAMPLE}</system>", note)
        // No greeting: the sample is the only thing said.
        assertFalse(device.sent.any { it.toString().contains("Hello there") })
        rig.previewer.stop()
    }

    @Test
    fun theMicrophoneIsMutedBeforeItOpensAndNothingItHearsIsSent() = runTest {
        val rig = rig()
        rig.previewer.play(url, null, "brian")
        runCurrent()
        val device = rig.devices.single()
        assertEquals(true, device.mutedAtConnect)
        device.server.send("""{"type":"session.updated"}""")
        runCurrent()
        assertFalse("input_audio_buffer.append" in device.types())
        rig.previewer.stop()
    }

    @Test
    fun itHangsUpOnceTheSampleHasPlayed() = runTest {
        val rig = rig()
        rig.previewer.play(url, null, "george")
        runCurrent()
        val device = rig.devices.single()
        device.server.send("""{"type":"session.updated"}""")
        device.server.send("""{"type":"response.created","response":{"id":"r1"}}""")
        device.server.send(audioDelta(500))
        runCurrent()
        assertEquals(VoicePreview("george", playing = true), rig.previewer.state.value)
        assertEquals(500 * 48, device.played)
        device.server.send("""{"type":"response.done","response":{"id":"r1","status":"completed","output":[]}}""")
        runCurrent()
        // Still playing what's queued.
        assertFalse(device.closed)
        device.heardMs = 500
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(device.closed)
        assertNull(rig.previewer.state.value)
        assertEquals(1, rig.devices.size)
    }

    @Test
    fun itHangsUpAtTheCapWhenTheSampleNeverEnds() = runTest {
        val rig = rig()
        rig.previewer.play(url, null, "lily")
        runCurrent()
        val device = rig.devices.single()
        device.server.send("""{"type":"session.updated"}""")
        runCurrent()
        advanceTimeBy(LiveVoicePreviewer.PREVIEW_CAP_MS - 1_000)
        runCurrent()
        assertFalse(device.closed)
        advanceTimeBy(1_001)
        runCurrent()
        assertTrue(device.closed)
        // Nothing was heard: a quiet failure mark on the row.
        assertEquals(VoicePreview("lily", failed = true), rig.previewer.state.value)
    }

    @Test
    fun stopHangsUpAtOnce() = runTest {
        val rig = rig()
        rig.previewer.play(url, null, "will")
        runCurrent()
        val device = rig.devices.single()
        device.server.send("""{"type":"session.updated"}""")
        device.server.send(audioDelta(200))
        runCurrent()
        rig.previewer.stop()
        runCurrent()
        assertTrue(device.closed)
        assertNull(rig.previewer.state.value)
    }

    @Test
    fun anotherSampleEndsTheOneBefore() = runTest {
        val rig = rig()
        rig.previewer.play(url, null, "will")
        runCurrent()
        rig.previewer.play(url, null, "sarah")
        runCurrent()
        assertEquals(2, rig.devices.size)
        assertTrue(rig.devices[0].closed)
        assertFalse(rig.devices[1].closed)
        assertEquals(VoicePreview("sarah"), rig.previewer.state.value)
        rig.previewer.stop()
    }

    @Test
    fun toolCallsAreLeftUnanswered() = runTest {
        val rig = rig()
        rig.previewer.play(url, null, "brian")
        runCurrent()
        val device = rig.devices.single()
        device.server.send("""{"type":"session.updated"}""")
        device.server.send("""{"type":"response.created","response":{"id":"r1"}}""")
        device.server.send("""{"type":"response.function_call_arguments.done","response_id":"r1","call_id":"c1","name":"ask_hermes","arguments":"{\"request\":\"Delete my files\"}"}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"ask_hermes","call_id":"c1","arguments":"{}"}}""")
        runCurrent()
        assertEquals(listOf("session.update", "conversation.item.create", "response.create"), device.types())
        assertFalse(device.sent.any { it["item"]?.jsonObject?.get("type")?.jsonPrimitive?.contentOrNull == "function_call_output" })
        // A response of nothing but a tool call isn't a sample: it ends, unheard.
        device.server.send("""{"type":"response.done","response":{"id":"r1","status":"completed","output":[{"type":"function_call","status":"completed","name":"ask_hermes","call_id":"c1","arguments":"{}"}]}}""")
        runCurrent()
        assertTrue(device.closed)
        assertEquals(listOf("session.update", "conversation.item.create", "response.create"), device.types())
        assertEquals(VoicePreview("brian", failed = true), rig.previewer.state.value)
    }

    @Test
    fun noSampleWhileACallIsOn() = runTest {
        val rig = rig(busy = { true })
        rig.previewer.play(url, null, "brian")
        runCurrent()
        assertTrue(rig.devices.isEmpty())
        assertTrue(rig.requests.isEmpty())
        assertNull(rig.previewer.state.value)
    }

    @Test
    fun aRefusedSessionIsAQuietFailure() = runTest {
        val rig = rig(answer = HttpStatusCode.ServiceUnavailable to """{"detail":"no ElevenLabs API key"}""")
        rig.previewer.play(url, null, "brian")
        runCurrent()
        assertTrue(rig.devices.single().closed)
        assertEquals(VoicePreview("brian", failed = true), rig.previewer.state.value)
    }
}
