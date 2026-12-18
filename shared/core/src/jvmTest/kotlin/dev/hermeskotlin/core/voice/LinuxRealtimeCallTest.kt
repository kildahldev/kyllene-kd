package dev.hermeskotlin.core.voice

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class LinuxRealtimeCallTest {
    private val url = "wss://voice.example.test/v1/realtime"
    private val token = "ek_synthetic.Secret-123"
    private val protocols = listOf("realtime", "openai-insecure-api-key.$token")

    @Test fun connectOpensTheSocketWithTheProtocolsAsGivenAndTheTokenNotInTheUrl() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, protocols) {}
            assertEquals(url, rig.sockets.url)
            assertEquals(protocols, rig.sockets.protocols)
            assertEquals(1, rig.sockets.opens)
            assertTrue(rig.microphone.started && rig.speaker.started)
        } finally { call.close() }
    }

    @Test fun connectReturnsOnlyOnceTheSocketIsOpen() = checkCall {
        val rig = Rig(openAtOnce = false); val call = rig.call()
        try {
            val pending = async(Dispatchers.IO) { call.connect(url, protocols) {} }
            while (rig.sockets.listener == null) delay(5)
            delay(50)
            assertFalse(pending.isCompleted)
            assertFalse(call.send("""{"type":"session.update"}"""))
            rig.sockets.listener!!.opened()
            pending.await()
            assertTrue(call.send("""{"type":"session.update"}"""))
            assertEquals(listOf("""{"type":"session.update"}"""), rig.sockets.socket.sent)
        } finally { call.close() }
    }

    @Test fun everyServerEventIsForwardedAsItCameAndAudioIsNotPlayedByTheCallItself() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, protocols) {}
            val frames = listOf(
                """{"type":"session.created","session":{"id":"conv_x"}}""",
                """{"type":"response.output_audio.delta","response_id":"r1","item_id":"i1","delta":"${base64Of(pcm16(1000, 2000, 3000))}"}""",
                """{"type":"response.output_audio_transcript.delta","response_id":"r1","delta":"Hé 你好 "}""",
                """{"type":"input_audio_buffer.speech_started","item_id":"msg_000002"}""",
                "not json at all",
            )
            frames.forEach { rig.sockets.listener!!.text(it) }
            assertEquals(frames, List(frames.size) { call.events.receive() })
            // Playing is the session's to ask for: nothing was queued, and the call sent nothing on its own.
            assertTrue(rig.speaker.pull(10, LINUX_REALTIME_RATE, 1).all { it == 0.toByte() })
            assertFalse(call.speaking())
            assertTrue(rig.sockets.socket.sent.isEmpty())
        } finally { call.close() }
    }

    @Test fun microphoneAudioReachesTheCallerIn40msChunksAfterEchoCancelling() = checkCall {
        val rig = Rig(); val call = rig.call()
        val chunks = CopyOnWriteArrayList<ByteArray>()
        try {
            call.connect(url, protocols) { chunks += it }
            val audio = (0 until 5).map { frame -> ShortArray(240) { (frame * 1000 + it).toShort() } }
            audio.forEach { rig.microphone.frame(pcm16(*it.toIntArray())) }
            assertEquals(5, rig.processor.captured)
            assertEquals(1, chunks.size)
            assertContentEquals(audio.take(4).flatMap { pcm16(*it.toIntArray()).toList() }.toByteArray(), chunks.single())
            assertTrue(call.micLevel() > 0f)
            // The socket is the session's: the call sends no appends of its own.
            assertTrue(rig.sockets.socket.sent.isEmpty())
        } finally { call.close() }
    }

    @Test fun microphoneAudioBeforeTheSocketOpensStillReachesTheCaller() = checkCall {
        val rig = Rig(openAtOnce = false); val call = rig.call()
        val chunks = CopyOnWriteArrayList<ByteArray>()
        try {
            val pending = async(Dispatchers.IO) { call.connect(url, protocols) { chunks += it } }
            while (rig.sockets.listener == null) delay(5)
            repeat(8) { index -> rig.microphone.frame(ByteArray(LINUX_REALTIME_FRAME_BYTES) { index.toByte() }) }
            assertEquals(2, chunks.size)
            assertEquals(listOf<Byte>(0, 1, 2, 3), chunks[0].toList().distinct())
            rig.sockets.listener!!.opened()
            pending.await()
        } finally { call.close() }
    }

    @Test fun aMutedCallPassesNoAudioOnButKeepsListening() = checkCall {
        val rig = Rig(); val call = rig.call()
        val chunks = CopyOnWriteArrayList<ByteArray>()
        try {
            call.setMuted(true)
            call.connect(url, protocols) { chunks += it }
            repeat(20) { rig.microphone.frame(pcm16(*IntArray(240) { 5000 })) }
            assertEquals(0f, call.micLevel())
            assertTrue(chunks.isEmpty())
            // The echo canceller kept seeing the microphone.
            assertEquals(20, rig.processor.captured)
            call.setMuted(false)
            repeat(4) { rig.microphone.frame(pcm16(*IntArray(240) { 5000 })) }
            assertEquals(1, chunks.size)
            assertTrue(call.micLevel() > 0f)
        } finally { call.close() }
    }

    @Test fun playedAudioGoesToTheSpeakerAtItsRateAndToTheEchoCanceller() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, protocols) {}
            call.play(pcm16(100, 200, 300, 400))
            assertTrue(call.speaking())
            // A 24 kHz mono pull gets the samples as they came; stereo gets each twice.
            assertContentEquals(pcm16(100, 200, 300, 400, 0, 0), rig.speaker.pull(6, LINUX_REALTIME_RATE, 1))
            call.play(pcm16(1000, 2000))
            assertContentEquals(pcm16(1000, 1000, 2000, 2000), rig.speaker.pull(2, LINUX_REALTIME_RATE, 2))
            // 48 kHz plays twice as many samples, the in-between ones interpolated.
            call.play(pcm16(0, 1000, 2000))
            assertContentEquals(pcm16(0, 500, 1000, 1500, 2000, 2000), rig.speaker.pull(6, 48_000, 1))
            assertEquals(3, rig.processor.rendered)
        } finally { call.close() }
    }

    @Test fun playedMsCountsWhatTheSpeakerPlayedNotWhatWasQueuedOrFlushed() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, protocols) {}
            // One second of voice arrives at once, as the service sends it.
            call.play(pcm16(*IntArray(LINUX_REALTIME_RATE) { 1000 }))
            assertEquals(0, call.playedMs())
            repeat(25) { rig.speaker.pull(480, 48_000, 2) } // 250 ms at 48 kHz stereo
            assertEquals(250, call.playedMs())
            call.flushPlayback()
            assertTrue(rig.speaker.pull(480, LINUX_REALTIME_RATE, 1).all { it == 0.toByte() })
            assertFalse(call.speaking())
            // The 750 ms flushed unheard never count, however long the speaker runs on.
            repeat(100) { rig.speaker.pull(240, LINUX_REALTIME_RATE, 1) }
            assertEquals(250, call.playedMs())
            call.play(pcm16(*IntArray(2_400) { 1 }))
            repeat(20) { rig.speaker.pull(240, LINUX_REALTIME_RATE, 1) }
            assertEquals(350, call.playedMs())
        } finally { call.close() }
    }

    @Test fun aSocketThatCantTakeAnEventEndsTheCallAsADrop() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, protocols) {}
            rig.sockets.socket.refuse = true
            assertFalse(call.send("""{"type":"input_audio_buffer.append","audio":""}"""))
            val end = call.events.receiveCatching()
            assertTrue(end.isClosed); assertNull(end.exceptionOrNull())
            assertNull(call.closeCode())
            assertTrue(rig.sockets.socket.cancelled)
        } finally { call.close() }
    }

    @Test fun closeIsIdempotentAndReleasesEverythingOnce() = checkCall {
        val rig = Rig(); val call = rig.call()
        val chunks = CopyOnWriteArrayList<ByteArray>()
        call.connect(url, protocols) { chunks += it }
        repeat(4) { rig.microphone.frame(pcm16(*IntArray(240) { 3000 })) }
        call.play(pcm16(1, 2, 3))
        call.close(); call.close()
        assertEquals(1, rig.microphone.closes); assertEquals(1, rig.speaker.closes); assertEquals(1, rig.processor.closes)
        assertEquals(listOf(1000), rig.sockets.socket.closes)
        assertFalse(call.send("""{"type":"response.create"}"""))
        assertTrue(call.events.receiveCatching().isClosed)
        assertEquals(0f, call.micLevel()); assertFalse(call.speaking())
        // Late device callbacks after the hang-up are ignored.
        repeat(4) { rig.microphone.frame(pcm16(*IntArray(240) { 3000 })) }
        assertEquals(1, chunks.size)
        call.play(pcm16(5, 5))
        assertTrue(rig.speaker.pull(2, LINUX_REALTIME_RATE, 1).all { it == 0.toByte() })
    }

    @Test fun aDeviceThatWontStopDoesntMakeCloseThrow() = checkCall {
        val rig = Rig(); rig.speaker.closeFailure = IllegalStateException("synthetic: stuck")
        val call = rig.call()
        call.connect(url, protocols) {}
        call.close()
        assertEquals(1, rig.microphone.closes); assertEquals(1, rig.processor.closes)
    }

    @Test fun closeBeforeConnectOpensNothing() = checkCall {
        val rig = Rig(); val call = rig.call()
        call.close()
        val failure = assertFailsWith<IllegalStateException> { call.connect(url, protocols) {} }
        assertEquals("The call was closed.", failure.message)
        assertFalse(rig.microphone.started || rig.speaker.started)
        assertNull(rig.sockets.listener)
    }

    @Test fun closeWhileConnectingFailsTheConnectAndReleasesTheDevices() = checkCall {
        val rig = Rig(openAtOnce = false); val call = rig.call()
        val pending = async(Dispatchers.IO) { runCatching { call.connect(url, protocols) {} } }
        while (rig.sockets.listener == null) delay(5)
        call.close()
        val failure = pending.await().exceptionOrNull()
        assertEquals("The call was closed.", failure?.message)
        assertEquals(1, rig.microphone.closes); assertEquals(1, rig.speaker.closes)
        // A handshake still in progress is cut off, not left to finish with the token.
        assertTrue(rig.sockets.socket.cancelled)
    }

    @Test fun cancellingConnectReleasesTheDevices() = checkCall {
        val rig = Rig(openAtOnce = false); val call = rig.call()
        val pending = async(Dispatchers.IO) { call.connect(url, protocols) {} }
        while (rig.sockets.listener == null) delay(5)
        pending.cancelAndJoin()
        assertEquals(1, rig.microphone.closes); assertEquals(1, rig.speaker.closes); assertEquals(1, rig.processor.closes)
        assertTrue(rig.sockets.socket.closes.isNotEmpty() || rig.sockets.socket.cancelled)
    }

    @Test fun aRefusedUpgradeSaysSoAndReleasesTheDevices() = checkCall {
        val rig = Rig(openAtOnce = false); val call = rig.call()
        val pending = async(Dispatchers.IO) { runCatching { call.connect(url, protocols) {} } }
        while (rig.sockets.listener == null) delay(5)
        rig.sockets.listener!!.failed(java.net.ProtocolException("Expected HTTP 101 response but was '401 Unauthorized'"), 401)
        val failure = pending.await().exceptionOrNull()
        assertEquals("The voice service refused the call (HTTP 401).", failure?.message)
        assertEquals(1, rig.microphone.closes)
        assertTrue(call.events.receiveCatching().isClosed)
    }

    @Test fun unavailableDevicesFailConnectWithoutOpeningTheSocket() = checkCall {
        val rig = Rig(); rig.microphone.failure = IllegalStateException("synthetic: no microphone")
        val call = rig.call()
        val failure = assertFailsWith<IllegalStateException> { call.connect(url, protocols) {} }
        assertEquals("The call's microphone or speaker isn't available.", failure.message)
        assertNull(rig.sockets.listener)
        assertEquals(1, rig.microphone.closes); assertEquals(1, rig.speaker.closes); assertEquals(1, rig.processor.closes)
    }

    @Test fun aServerCloseDeliversWhatCameBeforeThenEndsWithItsCode() = checkCall {
        for (code in listOf(1000, 4001)) {
            val rig = Rig(); val call = rig.call()
            try {
                call.connect(url, protocols) {}
                rig.sockets.listener!!.text("""{"type":"response.done"}""")
                rig.sockets.listener!!.closed(code, "Max call duration exceeded")
                assertEquals("""{"type":"response.done"}""", call.events.receive())
                val end = call.events.receiveCatching()
                assertTrue(end.isClosed); assertNull(end.exceptionOrNull())
                assertEquals(code, call.closeCode())
                withContext(Dispatchers.IO) { while (rig.microphone.closes == 0) Thread.sleep(5) }
                assertEquals(1, rig.speaker.closes)
                assertFalse(call.send("{}"))
            } finally { call.close() }
        }
    }

    @Test fun aLostConnectionEndsTheEventsAtOnceWithNoCode() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, protocols) {}
            rig.sockets.listener!!.text("""{"type":"response.created"}""")
            rig.sockets.listener!!.failed(java.io.EOFException(), null)
            // What the reader hadn't taken yet is withdrawn: the end comes next.
            val end = call.events.receiveCatching()
            assertTrue(end.isClosed); assertNull(end.exceptionOrNull())
            assertNull(call.closeCode())
        } finally { call.close() }
    }

    @Test fun aMicrophoneFailureEndsTheCall() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, protocols) {}
            rig.microphone.onFailure!!(IllegalStateException("The microphone returned an unsupported audio format."))
            assertTrue(call.events.receiveCatching().isClosed)
            assertNull(call.closeCode())
            assertTrue(rig.sockets.socket.cancelled)
        } finally { call.close() }
    }

    @Test fun theTokenNeverAppearsInMessagesOrOutput() = checkCall {
        val output = ByteArrayOutputStream()
        val out = System.out; val err = System.err
        val texts = mutableListOf<String>()
        try {
            PrintStream(output, true).let { System.setOut(it); System.setErr(it) }
            // A refused upgrade, a failure after opening, and a token that isn't a valid subprotocol.
            for (step in 0..2) {
                val rig = Rig(openAtOnce = step == 1); val call = rig.call()
                val offered = if (step == 2) listOf("realtime", "openai-insecure-api-key.bad token\r\nX: $token") else protocols
                val pending = async(Dispatchers.IO) { runCatching { call.connect(url, offered) {} } }
                if (step == 0) { while (rig.sockets.listener == null) delay(5); rig.sockets.listener!!.failed(RuntimeException("upgrade failed: $token"), 403) }
                val result = pending.await()
                if (step == 1) { rig.sockets.listener!!.failed(RuntimeException("socket closed: $token"), null) }
                texts += call.toString()
                result.exceptionOrNull()?.let { texts += chain(it) }
                call.events.receiveCatching().exceptionOrNull()?.let { texts += chain(it) }
                call.close()
                if (step == 2) assertNull(rig.sockets.listener)
            }
        } finally { System.setOut(out); System.setErr(err) }
        texts += output.toString()
        assertTrue(texts.size > 3)
        texts.forEach { assertFalse(it.contains("Secret-123"), "Token leaked in: $it") }
    }

    @Test fun onlySecureSocketsAreDialled() = checkCall {
        val rig = Rig(); val call = rig.call()
        assertFailsWith<IllegalArgumentException> { call.connect("ws://voice.example.test/v1/realtime", protocols) {} }
        assertNull(rig.sockets.listener)
        assertFalse(rig.microphone.started || rig.speaker.started)
    }

    @Test fun aReaderThatStopsEndsTheCallInsteadOfGrowingWithoutBound() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, protocols) {}
            repeat(LinuxRealtimeCall.MAX_QUEUED_EVENTS + 2) { rig.sockets.listener!!.text("""{"type":"rate_limits.updated"}""") }
            var taken = 0
            var result = call.events.receiveCatching()
            while (result.isSuccess) { taken++; result = call.events.receiveCatching() }
            assertTrue(taken < LinuxRealtimeCall.MAX_QUEUED_EVENTS)
            assertNull(call.closeCode())
            assertTrue(rig.sockets.socket.cancelled)
        } finally { call.close() }
    }

    /** The shared session drives this call as it drives Android's: one socket, its protocol, this call's audio. */
    @Test fun theSharedSessionRunsACallOverIt() = checkCall {
        val rig = Rig(); val device = rig.call()
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = RealtimeLiveSession(device, parent)
        try {
            val grant = RealtimeGrant(token, url, Json.parseToJsonElement("""{"type":"session.update","session":{"type":"realtime"}}""").jsonObject, "")
            session.open(grant, greet = false)
            assertEquals(1, rig.sockets.opens)
            assertEquals(protocols, rig.sockets.protocols)
            assertEquals("session.update", rig.sent().first()["type"]!!.jsonPrimitive.content)
            // The microphone's audio goes out through the session, as appends.
            repeat(4) { rig.microphone.frame(pcm16(*IntArray(240) { 4000 })) }
            val append = eventually { rig.sent().firstOrNull { it["type"]!!.jsonPrimitive.content == "input_audio_buffer.append" } }
            assertEquals(LINUX_REALTIME_FRAME_BYTES * 4, Base64.getDecoder().decode(append["audio"]!!.jsonPrimitive.content).size)

            val server = rig.sockets.listener!!
            server.text("""{"type":"session.updated"}""")
            assertEquals("session.started", Json.parseToJsonElement(session.events.receive()).jsonObject["type"]!!.jsonPrimitive.content)
            // One second of the voice: the session has it played; 200 ms of it is heard before the person cuts in.
            server.text("""{"type":"response.created","response":{"id":"r1"}}""")
            server.text("""{"type":"response.output_audio.delta","response_id":"r1","item_id":"item_1","content_index":0,"delta":"${base64Of(pcm16(*IntArray(LINUX_REALTIME_RATE) { 1000 }))}"}""")
            eventually { device.speaking().takeIf { it } }
            repeat(20) { rig.speaker.pull(240, LINUX_REALTIME_RATE, 1) }
            assertEquals(200, device.playedMs())
            server.text("""{"type":"input_audio_buffer.speech_started","item_id":"msg_000002"}""")
            val truncate = eventually { rig.sent().firstOrNull { it["type"]!!.jsonPrimitive.content == "conversation.item.truncate" } }
            assertEquals("item_1", truncate["item_id"]!!.jsonPrimitive.content)
            assertEquals(200, truncate["audio_end_ms"]!!.jsonPrimitive.long)
            // The rest isn't played, nor what still arrives of that item.
            assertTrue(rig.speaker.pull(240, LINUX_REALTIME_RATE, 1).all { it == 0.toByte() })
            server.text("""{"type":"response.output_audio.delta","response_id":"r1","item_id":"item_1","content_index":0,"delta":"${base64Of(pcm16(*IntArray(240) { 1000 }))}"}""")
            server.text("""{"type":"response.done","response":{"id":"r1","status":"cancelled","output":[]}}""")
            delay(100)
            assertTrue(rig.speaker.pull(240, LINUX_REALTIME_RATE, 1).all { it == 0.toByte() })
            assertEquals(200, device.playedMs())

            // The service ends the call: the session says why, from the close code.
            server.closed(1000, "closed")
            var closed: JsonObject? = null
            for (raw in session.events) Json.parseToJsonElement(raw).jsonObject.takeIf { it["type"]!!.jsonPrimitive.content == "session.closed" }?.let { closed = it }
            assertEquals("closed", closed!!["reason"]!!.jsonPrimitive.content)
            withContext(Dispatchers.IO) { while (rig.microphone.closes == 0) Thread.sleep(5) }
            assertEquals(1, rig.speaker.closes)
        } finally {
            session.close()
            parent.cancel()
        }
    }

    private class Rig(val openAtOnce: Boolean = true) {
        val sockets = FakeSockets(openAtOnce)
        val microphone = FakeMicrophone()
        val speaker = FakeSpeaker()
        val processor = PassThrough()
        fun call() = LinuxRealtimeCall(sockets, { microphone }, { speaker }, { processor })
        fun sent(): List<JsonObject> = sockets.socket.sent.map { Json.parseToJsonElement(it).jsonObject }
    }

    private class FakeSockets(private val openAtOnce: Boolean) : LinuxRealtimeSockets {
        @Volatile var url: String? = null
        @Volatile var protocols: List<String>? = null
        @Volatile var listener: LinuxRealtimeSocketListener? = null
        @Volatile var opens = 0
        val socket = FakeSocket()
        override fun open(url: String, protocols: List<String>, listener: LinuxRealtimeSocketListener): LinuxRealtimeSocket {
            this.url = url; this.protocols = protocols; this.listener = listener; opens++
            if (openAtOnce) listener.opened()
            return socket
        }
    }

    private class FakeSocket : LinuxRealtimeSocket {
        val sent = CopyOnWriteArrayList<String>()
        val closes = CopyOnWriteArrayList<Int>()
        @Volatile var cancelled = false
        @Volatile var refuse = false
        override fun send(text: String): Boolean { if (closes.isNotEmpty() || cancelled || refuse) return false; sent += text; return true }
        override fun close(code: Int, reason: String) { closes += code }
        override fun cancel() { cancelled = true }
    }

    private class FakeMicrophone : Microphone {
        var failure: Throwable? = null
        var started = false
        var closes = 0
        var onFrame: ((PcmFrame) -> Unit)? = null
        var onFailure: ((Throwable) -> Unit)? = null
        override fun start(onFrame: (PcmFrame) -> Unit, onFailure: (Throwable) -> Unit) {
            failure?.let { throw it }
            started = true; this.onFrame = onFrame; this.onFailure = onFailure
        }
        fun frame(bytes: ByteArray) { onFrame?.invoke(PcmFrame(bytes, LINUX_REALTIME_RATE, 1)) }
        override fun close() { closes++ }
    }

    private class FakeSpeaker : SpeechOutput {
        var started = false
        var closes = 0
        var closeFailure: Throwable? = null
        private var fill: ((ByteArray, Int, Int) -> Unit)? = null
        override fun start(fill: (bytes: ByteArray, sampleRate: Int, channels: Int) -> Unit, fail: (Throwable) -> Unit) {
            started = true; this.fill = fill
        }
        fun pull(frames: Int, rate: Int, channels: Int) = ByteArray(frames * channels * 2).also { fill!!(it, rate, channels) }
        override fun close() { closes++; closeFailure?.let { throw it } }
    }

    /** Takes the microphone as already 24 kHz mono and processed. */
    private class PassThrough : LinuxRealtimeEcho {
        var closes = 0
        var rendered = 0
        var captured = 0
        override fun capture(frame: PcmFrame): ByteArray { captured++; return frame.bytes.copyOf() }
        override fun render(bytes: ByteArray, sampleRate: Int, channels: Int) { rendered++ }
        override fun close() { closes++ }
    }

    private suspend fun <T : Any> eventually(read: () -> T?): T = withTimeout(5_000) {
        var value = read()
        while (value == null) { delay(5); value = read() }
        value
    }

    private fun chain(failure: Throwable): List<String> =
        generateSequence(failure) { it.cause }.flatMap { listOf(it.toString(), it.stackTraceToString()) }.toList()

    private fun checkCall(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(10_000, block) }
}

private fun pcm16(vararg samples: Int): ByteArray =
    ByteArray(samples.size * 2).also { samples.forEachIndexed { index, value -> it[index * 2] = value.toByte(); it[index * 2 + 1] = (value shr 8).toByte() } }

private fun base64Of(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

private fun ShortArray.toIntArray() = IntArray(size) { this[it].toInt() }
