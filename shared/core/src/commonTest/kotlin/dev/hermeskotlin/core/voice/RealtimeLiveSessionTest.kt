package dev.hermeskotlin.core.voice

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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
import kotlin.test.assertTrue

class RealtimeLiveSessionTest {

    /** The device side, played by the test: what the session sent, played and flushed. */
    private class FakeDevice : RealtimeCall {
        val server = Channel<String>(Channel.UNLIMITED)
        override val events: ReceiveChannel<String> = server
        val sent = MutableStateFlow<List<JsonObject>>(emptyList())
        var protocols: List<String> = emptyList()
        var played = 0
        var flushes = 0
        var heardMs = 0L
        var closed = false
        var code: Int? = null

        override suspend fun connect(url: String, protocols: List<String>, onMicFrame: (ByteArray) -> Unit) {
            this.protocols = protocols
        }

        override fun closeCode() = code

        override fun send(event: String): Boolean {
            sent.update { it + Json.parseToJsonElement(event).jsonObject }
            return true
        }

        override fun play(pcm: ByteArray) {
            played += pcm.size
        }

        override fun flushPlayback() {
            flushes++
        }

        override fun playedMs() = heardMs
        override fun speaking() = false
        override fun micLevel() = 0f
        override fun setMuted(muted: Boolean) = Unit

        override fun close() {
            closed = true
            server.close()
        }

        fun types() = sent.value.map { it["type"]!!.jsonPrimitive.content }

        /** The `<system>` texts sent as user items, in order. */
        fun notes() = sent.value.filter { it["type"]?.jsonPrimitive?.contentOrNull == "conversation.item.create" && it["item"]!!.jsonObject["type"]!!.jsonPrimitive.content == "message" }
            .map { it["item"]!!.jsonObject["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content }
    }

    private val grant = RealtimeGrant(
        token = "tok",
        url = "wss://api.elevenlabs.io/v1/convai/realtime",
        sessionUpdate = Json.parseToJsonElement("""{"type":"session.update","session":{"type":"realtime"}}""").jsonObject,
        greeting = "Hey, what can I do?",
    )

    private suspend fun ReceiveChannel<String>.next(): JsonObject = withTimeout(5_000) { Json.parseToJsonElement(receive()).jsonObject }

    @Test
    fun theSessionGoesFirstThenTheGreetingOnceItIsInForce() = runTest {
        val device = FakeDevice()
        val call = RealtimeLiveSession(device, backgroundScope)
        call.open(grant)
        assertEquals(listOf("realtime", "openai-insecure-api-key.tok"), device.protocols)
        assertEquals(listOf("session.update"), device.types())
        device.server.send("""{"type":"session.created"}""")
        device.server.send("""{"type":"session.updated"}""")
        assertEquals("session.started", call.events.next()["type"]!!.jsonPrimitive.content)
        device.sent.first { it.size >= 3 }
        assertEquals(listOf("<system>Say this to the user now, word for word, then stop: Hey, what can I do?</system>"), device.notes())
        assertEquals("response.create", device.types().last())
        call.close()
        assertTrue(device.closed)
    }

    @Test
    fun aToolCallIsAnsweredAtOnceAndHandedOverAsADelegation() = runTest {
        val device = FakeDevice()
        val call = RealtimeLiveSession(device, backgroundScope)
        call.open(grant, greet = false)
        device.server.send("""{"type":"session.updated"}""")
        call.events.next()
        device.server.send("""{"type":"response.created","response":{"id":"r1"}}""")
        device.server.send("""{"type":"response.function_call_arguments.done","response_id":"r1","call_id":"chatcmpl-tool-1","name":"ask_hermes","arguments":"{\"request\": \"Check my calendar\"}"}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"ask_hermes","call_id":"chatcmpl-tool-1","arguments":"{\"request\": \"Check my calendar\"}"}}""")
        val delegation = assertDelegation(call.events.next())
        assertEquals(LiveEvent.Delegation("chatcmpl-tool-1", HandOff.Ask, "Check my calendar"), delegation)
        val output = device.sent.value.last { it["type"]!!.jsonPrimitive.content == "conversation.item.create" }["item"]!!.jsonObject
        assertEquals("function_call_output", output["type"]!!.jsonPrimitive.content)
        assertEquals("""{"status":"working"}""", output["output"]!!.jsonPrimitive.content)
        // The server answers the output with its own turn: no response is asked for meanwhile.
        assertTrue("response.create" !in device.types())

        // A steer goes to the running request.
        device.server.send("""{"type":"response.done","response":{"id":"r1","status":"completed","output":[]}}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"steer_hermes","call_id":"chatcmpl-tool-2","arguments":"{\"message\": \"Only tomorrow\"}"}}""")
        assertEquals(LiveEvent.Delegation("chatcmpl-tool-1", HandOff.Steer, "Only tomorrow"), assertDelegation(call.events.next()))
        call.close()
    }

    @Test
    fun hermesRepliesWaitForTheResponseRunningAndGoOneAtATime() = runTest {
        val device = FakeDevice()
        val call = RealtimeLiveSession(device, backgroundScope)
        call.open(grant, greet = false)
        device.server.send("""{"type":"session.updated"}""")
        call.events.next()
        // The server's own response is on (its words coming back say it's been taken in).
        device.server.send("""{"type":"response.created","response":{"id":"auto"}}""")
        device.server.send("""{"type":"response.output_audio_transcript.delta","response_id":"auto","item_id":"i0","delta":"On it."}""")
        call.events.next()
        call.send(LiveCommands.commentary("say_1", "d1", "It's sunny."))
        call.send(LiveCommands.commentary("say_2", "d1", "Light wind."))
        device.server.send("""{"type":"response.output_audio_transcript.delta","response_id":"auto","item_id":"i0","delta":" Checking."}""")
        call.events.next()
        assertTrue(device.notes().isEmpty())
        device.server.send("""{"type":"response.done","response":{"id":"auto","status":"completed","output":[]}}""")
        device.sent.first { sent -> sent.any { it["type"]!!.jsonPrimitive.content == "response.create" } }
        assertEquals(listOf("<system>Say this to the user now, word for word, then stop: It's sunny.</system>"), device.notes())
        device.server.send("""{"type":"response.created","response":{"id":"r2"}}""")
        device.server.send("""{"type":"response.done","response":{"id":"r2","status":"completed","output":[]}}""")
        device.sent.first { sent -> sent.count { it["type"]!!.jsonPrimitive.content == "response.create" } == 2 }
        assertEquals("<system>Say this to the user now, word for word, then stop: Light wind.</system>", device.notes().last())
        call.close()
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun talkingOverTheVoiceCutsItAtOnceAndKeepsOnlyWhatWasHeard() = runTest {
        val device = FakeDevice()
        val call = RealtimeLiveSession(device, backgroundScope)
        call.open(grant, greet = false)
        device.server.send("""{"type":"session.updated"}""")
        call.events.next()
        // Two seconds of audio (24 kHz, 16-bit: 48 bytes a millisecond), of which 500 ms were heard.
        val audio = Base64.encode(ByteArray(96_000))
        device.server.send("""{"type":"response.created","response":{"id":"r1"}}""")
        device.server.send("""{"type":"response.output_audio.delta","response_id":"r1","item_id":"item_1","content_index":0,"delta":"$audio"}""")
        withTimeout(5_000) { while (device.played < 96_000) kotlinx.coroutines.yield() }
        device.heardMs = 500
        device.server.send("""{"type":"input_audio_buffer.speech_started","audio_start_ms":10,"item_id":"msg_2"}""")
        device.sent.first { sent -> sent.any { it["type"]!!.jsonPrimitive.content == "conversation.item.truncate" } }
        val truncate = device.sent.value.last()
        assertEquals("item_1", truncate["item_id"]!!.jsonPrimitive.content)
        assertEquals(500, truncate["audio_end_ms"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, device.flushes)
        // The rest of the cut reply, still streaming in, isn't played.
        device.server.send("""{"type":"response.output_audio.delta","response_id":"r1","item_id":"item_1","content_index":0,"delta":"$audio"}""")
        device.server.send("""{"type":"response.done","response":{"id":"r1","status":"cancelled","output":[]}}""")
        device.server.send("""{"type":"input_audio_buffer.speech_stopped"}""")
        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_2","transcript":"Wait"}""")
        val heard = call.events.next()
        assertEquals("session.input_transcript.delta", heard["type"]!!.jsonPrimitive.content)
        assertEquals(96_000, device.played)
        call.close()
    }

    @Test
    fun theServerClosingAtTheCapEndsTheCallAsNormal() = runTest {
        val device = FakeDevice()
        val call = RealtimeLiveSession(device, backgroundScope, sessionLimitMs = 0)
        call.open(grant, greet = false)
        device.code = 1000
        device.server.close()
        val closed = call.events.next()
        assertEquals("session.closed", closed["type"]!!.jsonPrimitive.content)
        assertEquals("session_limit", closed["reason"]!!.jsonPrimitive.content)
        assertEquals(LiveEvent.Closed("session_limit", null), parseLiveEvent(closed.toString()))
    }

    /** Hermes' answer in three sentences, the first cut off half-heard by the person: returns the session at that point. */
    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun cutInOnHermesAnswer(device: FakeDevice, call: RealtimeLiveSession) {
        device.server.send("""{"type":"session.updated"}""")
        call.events.next()
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"ask_hermes","call_id":"c1","arguments":"{\"request\": \"Book a table\"}"}}""")
        assertDelegation(call.events.next())
        call.send(LiveCommands.commentary("say_1", "c1", "The table is booked for seven."))
        call.send(LiveCommands.commentary("say_2", "c1", "It's at Roma on Main Street."))
        call.send(LiveCommands.commentary("say_3", "c1", "They hold it for fifteen minutes."))
        device.sent.first { sent -> sent.any { it["type"]!!.jsonPrimitive.content == "response.create" } }
        device.server.send("""{"type":"response.created","response":{"id":"r1"}}""")
        device.server.send("""{"type":"response.output_audio.delta","response_id":"r1","item_id":"item_1","content_index":0,"delta":"${Base64.encode(ByteArray(96_000))}"}""")
        withTimeout(5_000) { while (device.played < 96_000) kotlinx.coroutines.yield() }
        device.heardMs = 500
        device.server.send("""{"type":"input_audio_buffer.speech_started","item_id":"msg_2"}""")
        device.sent.first { sent -> sent.any { it["type"]!!.jsonPrimitive.content == "conversation.item.truncate" } }
        device.server.send("""{"type":"response.done","response":{"id":"r1","status":"cancelled","output":[]}}""")
    }

    private fun FakeDevice.said() = notes().filter { "word for word" in it }.map { it.substringAfter("then stop: ").removeSuffix("</system>") }

    @Test
    fun aCutInWithNoWordsResumesHermesAnswerFromTheCutSentence() = runTest {
        val device = FakeDevice()
        val call = RealtimeLiveSession(device, backgroundScope)
        call.open(grant, greet = false)
        cutInOnHermesAnswer(device, call)
        device.server.send("""{"type":"input_audio_buffer.speech_stopped"}""")
        // No words came in for it: the cut sentence again, from its start.
        device.sent.first { device.said().size == 2 }
        assertEquals(listOf("The table is booked for seven.", "The table is booked for seven."), device.said())
        device.server.send("""{"type":"response.created","response":{"id":"r2"}}""")
        device.server.send("""{"type":"response.done","response":{"id":"r2","status":"completed","output":[]}}""")
        device.sent.first { device.said().size == 3 }
        device.server.send("""{"type":"response.created","response":{"id":"r3"}}""")
        device.server.send("""{"type":"response.done","response":{"id":"r3","status":"completed","output":[]}}""")
        device.sent.first { device.said().size == 4 }
        assertEquals(listOf("The table is booked for seven.", "The table is booked for seven.", "It's at Roma on Main Street.", "They hold it for fifteen minutes."), device.said())
        call.close()
    }

    @Test
    fun continueResumesTheAnswerAndIsNotHandedToHermes() = runTest {
        val device = FakeDevice()
        val call = RealtimeLiveSession(device, backgroundScope)
        call.open(grant, greet = false)
        cutInOnHermesAnswer(device, call)
        device.server.send("""{"type":"input_audio_buffer.speech_stopped"}""")
        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_2","transcript":"Continue."}""")
        assertEquals("session.input_transcript.delta", call.events.next()["type"]!!.jsonPrimitive.content)
        // The server answers "continue" itself, and hands it over: its reply is cancelled, the tool answered here.
        device.server.send("""{"type":"response.created","response":{"id":"auto"}}""")
        device.server.send("""{"type":"response.output_audio_transcript.delta","response_id":"auto","item_id":"i9","delta":"Sure, let me check."}""")
        device.server.send("""{"type":"response.output_audio.delta","response_id":"auto","item_id":"i9","content_index":0,"delta":"${Base64.encode(ByteArray(4_800))}"}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"ask_hermes","call_id":"c2","arguments":"{\"request\": \"Continue the booking details\"}"}}""")
        device.server.send("""{"type":"response.done","response":{"id":"auto","status":"cancelled","output":[]}}""")
        device.sent.first { device.said().size == 2 }
        assertTrue("response.cancel" in device.types())
        val output = device.sent.value.last { it["type"]!!.jsonPrimitive.content == "conversation.item.create" && it["item"]!!.jsonObject["type"]!!.jsonPrimitive.content == "function_call_output" }["item"]!!.jsonObject
        assertEquals("c2", output["call_id"]!!.jsonPrimitive.content)
        assertTrue("\"continuing\"" in output["output"]!!.jsonPrimitive.content)
        assertEquals("The table is booked for seven.", device.said().last())
        // Nothing of the server's own reply was played or shown, and no delegation came out: the next event is the
        // person's next words.
        assertEquals(96_000, device.played)
        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_3","transcript":"Thanks"}""")
        assertEquals("session.input_transcript.delta", call.events.next()["type"]!!.jsonPrimitive.content)
        call.close()
    }

    @Test
    fun aNewRequestDropsTheHeldAnswer() = runTest {
        val device = FakeDevice()
        val call = RealtimeLiveSession(device, backgroundScope)
        call.open(grant, greet = false)
        cutInOnHermesAnswer(device, call)
        device.server.send("""{"type":"input_audio_buffer.speech_stopped"}""")
        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_2","transcript":"Find me a taxi instead."}""")
        call.events.next()
        device.server.send("""{"type":"response.created","response":{"id":"auto"}}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"ask_hermes","call_id":"c2","arguments":"{\"request\": \"Find a taxi\"}"}}""")
        assertEquals(LiveEvent.Delegation("c2", HandOff.Ask, "Find a taxi"), assertDelegation(call.events.next()))
        device.server.send("""{"type":"response.done","response":{"id":"auto","status":"completed","output":[]}}""")
        assertTrue("response.cancel" !in device.types())
        // The new request's answer is said; nothing of the old one.
        call.send(LiveCommands.commentary("say_4", "c2", "A taxi is on its way."))
        device.sent.first { device.said().size == 2 }
        kotlinx.coroutines.delay(70_000)
        assertEquals(listOf("The table is booked for seven.", "A taxi is on its way."), device.said())
        call.close()
    }

    @Test
    fun cancelHermesDropsTheHeldAnswerForGood() = runTest {
        val device = FakeDevice()
        val call = RealtimeLiveSession(device, backgroundScope)
        call.open(grant, greet = false)
        cutInOnHermesAnswer(device, call)
        device.server.send("""{"type":"input_audio_buffer.speech_stopped"}""")
        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_2","transcript":"Cancel the booking."}""")
        call.events.next()
        device.server.send("""{"type":"response.created","response":{"id":"auto"}}""")
        device.server.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","name":"cancel_hermes","call_id":"c2","arguments":"{}"}}""")
        assertEquals(HandOff.Cancel, assertDelegation(call.events.next()).action)
        device.server.send("""{"type":"response.done","response":{"id":"auto","status":"completed","output":[]}}""")
        // A "continue" now has nothing to bring back.
        device.server.send("""{"type":"input_audio_buffer.speech_started"}""")
        device.server.send("""{"type":"input_audio_buffer.speech_stopped"}""")
        device.server.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_3","transcript":"Continue."}""")
        call.events.next()
        kotlinx.coroutines.delay(70_000)
        assertEquals(listOf("The table is booked for seven."), device.said())
        assertTrue("response.cancel" !in device.types())
        call.close()
    }

    private fun assertDelegation(event: JsonObject): LiveEvent.Delegation =
        parseLiveEvent(event.toString()) as LiveEvent.Delegation
}