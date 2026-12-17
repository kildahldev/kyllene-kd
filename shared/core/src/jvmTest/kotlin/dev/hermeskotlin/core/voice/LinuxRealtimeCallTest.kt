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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class LinuxRealtimeCallTest {
    private val url = "wss://voice.example.test/v1/realtime"
    private val token = "ek_synthetic.Secret-123"

    @Test fun connectOpensTheSocketWithTheTokenOnlyInTheSubprotocols() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            assertEquals(url, rig.sockets.url)
            assertEquals(listOf("realtime", "openai-insecure-api-key.$token"), rig.sockets.protocols)
            assertFalse(rig.sockets.url.orEmpty().contains(token))
            assertTrue(rig.microphone.started && rig.speaker.started)
        } finally { call.close() }
    }

    @Test fun connectReturnsOnlyOnceTheSocketIsOpen() = checkCall {
        val rig = Rig(openAtOnce = false); val call = rig.call()
        try {
            val pending = async(Dispatchers.IO) { call.connect(url, token) }
            while (rig.sockets.listener == null) delay(5)
            delay(50)
            assertFalse(pending.isCompleted)
            assertFalse(call.send("""{"type":"session.update"}"""))
            rig.sockets.listener!!.opened()
            pending.await()
            assertTrue(call.send("""{"type":"session.update"}"""))
            assertEquals("""{"type":"session.update"}""", rig.sockets.socket.sent.last())
        } finally { call.close() }
    }

    @Test fun everyServerEventIsForwardedAsItCameIncludingAudio() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            val frames = listOf(
                """{"type":"session.created","session":{"id":"conv_x"}}""",
                """{"type":"response.output_audio.delta","response_id":"r1","item_id":"i1","delta":"${base64Of(pcm16(1, 2, 3))}"}""",
                """{"type":"response.output_audio_transcript.delta","response_id":"r1","delta":"Hé 你好 "}""",
                "not json at all",
            )
            frames.forEach { rig.sockets.listener!!.text(it) }
            assertEquals(frames, List(frames.size) { call.events.receive() })
        } finally { call.close() }
    }

    @Test fun microphoneAudioGoesOutAsBase64AppendsOf40ms() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            val audio = (0 until 4).map { frame -> ShortArray(240) { (frame * 1000 + it).toShort() } }
            audio.forEach { rig.microphone.frame(pcm16(*it.toIntArray())) }
            val appends = rig.sockets.socket.sent.filter { it.contains("input_audio_buffer.append") }
            assertEquals(1, appends.size)
            val event = Json.parseToJsonElement(appends.single()).jsonObject
            assertEquals("input_audio_buffer.append", event["type"]!!.jsonPrimitive.content)
            val decoded = Base64.getDecoder().decode(event["audio"]!!.jsonPrimitive.content)
            assertEquals(LINUX_REALTIME_FRAME_BYTES * 4, decoded.size)
            assertContentEquals(audio.flatMap { pcm16(*it.toIntArray()).toList() }.toByteArray(), decoded)
            assertTrue(call.micLevel() > 0f)
        } finally { call.close() }
    }

    @Test fun audioCapturedBeforeTheSocketOpensIsSentFirstInOrder() = checkCall {
        val rig = Rig(openAtOnce = false); val call = rig.call()
        try {
            val pending = async(Dispatchers.IO) { call.connect(url, token) }
            while (rig.sockets.listener == null) delay(5)
            repeat(8) { index -> rig.microphone.frame(ByteArray(LINUX_REALTIME_FRAME_BYTES) { index.toByte() }) }
            assertTrue(rig.sockets.socket.sent.isEmpty())
            rig.sockets.listener!!.opened()
            pending.await()
            val chunks = rig.sockets.socket.sent.map { Base64.getDecoder().decode(Json.parseToJsonElement(it).jsonObject["audio"]!!.jsonPrimitive.content) }
            assertEquals(2, chunks.size)
            assertEquals(listOf<Byte>(0, 1, 2, 3), chunks[0].toList().distinct())
            assertEquals(listOf<Byte>(4, 5, 6, 7), chunks[1].toList().distinct())
        } finally { call.close() }
    }

    @Test fun aMutedCallSendsNoAudioButKeepsTheSocketAlive() = checkCall {
        val rig = Rig(); val call = rig.call(keepAliveMs = 100)
        try {
            call.setMuted(true)
            call.connect(url, token)
            repeat(20) { rig.microphone.frame(pcm16(*IntArray(240) { 5000 })) }
            assertEquals(0f, call.micLevel())
            withTimeout(3_000) { while (rig.sockets.socket.sent.isEmpty()) delay(10) }
            assertEquals(LinuxRealtimeWire.KEEP_ALIVE, rig.sockets.socket.sent.first())
            call.setMuted(false)
            repeat(4) { rig.microphone.frame(pcm16(*IntArray(240) { 5000 })) }
            assertTrue(rig.sockets.socket.sent.any { it != LinuxRealtimeWire.KEEP_ALIVE })
        } finally { call.close() }
    }

    @Test fun audioDeltasArePlayedAtTheSpeakersRate() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            rig.delta("r1", pcm16(100, 200, 300, 400))
            assertTrue(call.speaking())
            // A 24 kHz mono pull gets the samples as they came; stereo gets each twice.
            assertContentEquals(pcm16(100, 200, 300, 400, 0, 0), rig.speaker.pull(6, LINUX_REALTIME_RATE, 1))
            rig.delta("r1", pcm16(1000, 2000))
            assertContentEquals(pcm16(1000, 1000, 2000, 2000), rig.speaker.pull(2, LINUX_REALTIME_RATE, 2))
            // 48 kHz plays twice as many samples, the in-between ones interpolated.
            rig.delta("r1", pcm16(0, 1000, 2000))
            assertContentEquals(pcm16(0, 500, 1000, 1500, 2000, 2000), rig.speaker.pull(6, 48_000, 1))
            assertTrue(rig.processor.rendered > 0)
        } finally { call.close() }
    }

    @Test fun speechStartedStopsThePlaybackAtOnceAndDropsTheRestOfThatReply() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            rig.delta("r1", pcm16(*IntArray(LINUX_REALTIME_RATE) { 1000 }))
            assertEquals(1000, sample16(rig.speaker.pull(10, LINUX_REALTIME_RATE, 1), 0))
            val started = """{"type":"input_audio_buffer.speech_started","audio_start_ms":210,"item_id":"msg_000002"}"""
            rig.sockets.listener!!.text(started)
            assertTrue(rig.speaker.pull(10, LINUX_REALTIME_RATE, 1).all { it == 0.toByte() })
            // The service keeps sending the reply it is about to cancel: none of it plays.
            rig.delta("r1", pcm16(*IntArray(100) { 1000 }))
            assertTrue(rig.speaker.pull(10, LINUX_REALTIME_RATE, 1).all { it == 0.toByte() })
            // The next reply does.
            rig.delta("r2", pcm16(7, 8))
            assertContentEquals(pcm16(7, 8), rig.speaker.pull(2, LINUX_REALTIME_RATE, 1))
            // The event itself still reaches the caller.
            val seen = List(4) { call.events.receive() }
            assertEquals(started, seen[1])
        } finally { call.close() }
    }

    @Test fun speechStartedSilencesAReplyThatHasNotSentAudioYet() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            rig.delta("r1", pcm16(1, 2))
            rig.speaker.pull(2, LINUX_REALTIME_RATE, 1)
            rig.sockets.listener!!.text("""{"type":"response.created","response":{"id":"r2","status":"in_progress"}}""")
            rig.sockets.listener!!.text("""{"type":"input_audio_buffer.speech_started","item_id":"msg_000003"}""")
            // The service cancels r2 a moment later; what it sent meanwhile mustn't play over the person.
            rig.delta("r2", pcm16(*IntArray(100) { 1000 }))
            assertTrue(rig.speaker.pull(10, LINUX_REALTIME_RATE, 1).all { it == 0.toByte() })
        } finally { call.close() }
    }

    @Test fun aSocketThatCantTakeTheMicrophonesAudioEndsTheCall() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            rig.sockets.socket.refuse = true
            repeat(4) { rig.microphone.frame(pcm16(*IntArray(240) { 100 })) }
            assertEquals("The call lost its connection to the voice service.", call.events.receiveCatching().exceptionOrNull()?.message)
        } finally { call.close() }
    }

    @Test fun flushPlaybackDropsQueuedAudio() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            rig.delta("r1", pcm16(*IntArray(4_800) { 1000 }))
            call.flushPlayback()
            assertTrue(rig.speaker.pull(10, LINUX_REALTIME_RATE, 1).all { it == 0.toByte() })
            assertFalse(call.speaking())
        } finally { call.close() }
    }

    @Test fun closeIsIdempotentAndReleasesEverythingOnce() = checkCall {
        val rig = Rig(); val call = rig.call()
        call.connect(url, token)
        rig.microphone.frame(pcm16(*IntArray(240) { 3000 }))
        rig.delta("r1", pcm16(1, 2, 3))
        call.close(); call.close()
        assertEquals(1, rig.microphone.closes); assertEquals(1, rig.speaker.closes); assertEquals(1, rig.processor.closes)
        assertEquals(listOf(1000), rig.sockets.socket.closes)
        assertFalse(call.send("""{"type":"response.create"}"""))
        assertTrue(call.events.receiveCatching().isClosed)
        assertEquals(0f, call.micLevel()); assertFalse(call.speaking())
        // A late device callback after the hang-up is ignored.
        val sent = rig.sockets.socket.sent.size
        repeat(4) { rig.microphone.frame(pcm16(*IntArray(240) { 3000 })) }
        assertEquals(sent, rig.sockets.socket.sent.size)
        assertEquals(0f, call.micLevel())
    }

    @Test fun closeBeforeConnectOpensNothing() = checkCall {
        val rig = Rig(); val call = rig.call()
        call.close()
        val failure = assertFailsWith<IllegalStateException> { call.connect(url, token) }
        assertEquals("The call was closed.", failure.message)
        assertFalse(rig.microphone.started || rig.speaker.started)
        assertNull(rig.sockets.listener)
    }

    @Test fun closeWhileConnectingFailsTheConnectAndReleasesTheDevices() = checkCall {
        val rig = Rig(openAtOnce = false); val call = rig.call()
        val pending = async(Dispatchers.IO) { runCatching { call.connect(url, token) } }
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
        val pending = async(Dispatchers.IO) { call.connect(url, token) }
        while (rig.sockets.listener == null) delay(5)
        pending.cancelAndJoin()
        assertEquals(1, rig.microphone.closes); assertEquals(1, rig.speaker.closes); assertEquals(1, rig.processor.closes)
        assertTrue(rig.sockets.socket.closes.isNotEmpty() || rig.sockets.socket.cancelled)
    }

    @Test fun aRefusedUpgradeSaysSoAndReleasesTheDevices() = checkCall {
        val rig = Rig(openAtOnce = false); val call = rig.call()
        val pending = async(Dispatchers.IO) { runCatching { call.connect(url, token) } }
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
        val failure = assertFailsWith<IllegalStateException> { call.connect(url, token) }
        assertEquals("The call's microphone or speaker isn't available.", failure.message)
        assertNull(rig.sockets.listener)
        assertEquals(1, rig.microphone.closes); assertEquals(1, rig.speaker.closes); assertEquals(1, rig.processor.closes)
    }

    @Test fun aNormalServerCloseDeliversWhatCameBeforeThenEnds() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            rig.sockets.listener!!.text("""{"type":"response.done"}""")
            rig.sockets.listener!!.closed(1000, "Max call duration exceeded")
            assertEquals("""{"type":"response.done"}""", call.events.receive())
            val end = call.events.receiveCatching()
            assertTrue(end.isClosed); assertNull(end.exceptionOrNull())
            withContext(Dispatchers.IO) { while (rig.microphone.closes == 0) Thread.sleep(5) }
            assertEquals(1, rig.speaker.closes)
            assertFalse(call.send("{}"))
        } finally { call.close() }
    }

    @Test fun aLostConnectionClosesEventsWithTheFailure() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            rig.sockets.listener!!.failed(java.io.EOFException(), null)
            val end = call.events.receiveCatching()
            assertEquals("The call lost its connection to the voice service.", end.exceptionOrNull()?.message)
        } finally { call.close() }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun aFailureWithdrawsAnEventWaitingForTheReader() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            rig.sockets.listener!!.text("""{"type":"response.created"}""")
            while (call.events.isEmpty) kotlinx.coroutines.yield()
            rig.sockets.listener!!.failed(java.io.EOFException(), null)
            val result = call.events.receiveCatching()
            assertTrue(result.isClosed)
            assertEquals("The call lost its connection to the voice service.", result.exceptionOrNull()?.message)
        } finally { call.close() }
    }

    @Test fun aMicrophoneFailureEndsTheCall() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            rig.microphone.onFailure!!(IllegalStateException("The microphone returned an unsupported audio format."))
            assertEquals("The microphone returned an unsupported audio format.", call.events.receiveCatching().exceptionOrNull()?.message)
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
                val pending = async(Dispatchers.IO) { runCatching { call.connect(url, if (step == 2) "bad token\r\nX: $token" else token) } }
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
        assertTrue(texts.size > 4)
        texts.forEach { assertFalse(it.contains("Secret-123"), "Token leaked in: $it") }
    }

    @Test fun onlySecureSocketsAreDialled() = checkCall {
        val rig = Rig(); val call = rig.call()
        assertFailsWith<IllegalArgumentException> { call.connect("ws://voice.example.test/v1/realtime", token) }
        assertNull(rig.sockets.listener)
        assertFalse(rig.microphone.started || rig.speaker.started)
    }

    @Test fun aReaderThatStopsEndsTheCallInsteadOfGrowingWithoutBound() = checkCall {
        val rig = Rig(); val call = rig.call()
        try {
            call.connect(url, token)
            repeat(LinuxRealtimeCall.MAX_QUEUED_EVENTS + 2) { rig.sockets.listener!!.text("""{"type":"rate_limits.updated"}""") }
            var result = call.events.receiveCatching()
            while (result.isSuccess) result = call.events.receiveCatching()
            assertEquals("The call's event queue is full.", result.exceptionOrNull()?.message)
        } finally { call.close() }
    }

    private class Rig(val openAtOnce: Boolean = true) {
        val sockets = FakeSockets(openAtOnce)
        val microphone = FakeMicrophone()
        val speaker = FakeSpeaker()
        val processor = PassThrough()
        fun call(keepAliveMs: Long = 0) = LinuxRealtimeCall(sockets, { microphone }, { speaker }, { processor }, keepAliveMs)
        fun delta(response: String, audio: ByteArray) =
            sockets.listener!!.text("""{"type":"response.output_audio.delta","response_id":"$response","delta":"${base64Of(audio)}"}""")
    }

    private class FakeSockets(private val openAtOnce: Boolean) : LinuxRealtimeSockets {
        @Volatile var url: String? = null
        @Volatile var protocols: List<String>? = null
        @Volatile var listener: LinuxRealtimeSocketListener? = null
        val socket = FakeSocket()
        override fun open(url: String, protocols: List<String>, listener: LinuxRealtimeSocketListener): LinuxRealtimeSocket {
            this.url = url; this.protocols = protocols; this.listener = listener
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
        private var fill: ((ByteArray, Int, Int) -> Unit)? = null
        override fun start(fill: (bytes: ByteArray, sampleRate: Int, channels: Int) -> Unit, fail: (Throwable) -> Unit) {
            started = true; this.fill = fill
        }
        fun pull(frames: Int, rate: Int, channels: Int) = ByteArray(frames * channels * 2).also { fill!!(it, rate, channels) }
        override fun close() { closes++ }
    }

    /** Takes the microphone as already 24 kHz mono and processed. */
    private class PassThrough : LinuxRealtimeEcho {
        var closes = 0
        var rendered = 0
        override fun capture(frame: PcmFrame) = frame.bytes.copyOf()
        override fun render(bytes: ByteArray, sampleRate: Int, channels: Int) { rendered++ }
        override fun close() { closes++ }
    }

    private fun chain(failure: Throwable): List<String> =
        generateSequence(failure) { it.cause }.flatMap { listOf(it.toString(), it.stackTraceToString()) }.toList()

    private fun checkCall(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(10_000, block) }
}

private fun pcm16(vararg samples: Int): ByteArray =
    ByteArray(samples.size * 2).also { samples.forEachIndexed { index, value -> it[index * 2] = value.toByte(); it[index * 2 + 1] = (value shr 8).toByte() } }

private fun sample16(bytes: ByteArray, index: Int): Int = ((bytes[index * 2].toInt() and 255) or (bytes[index * 2 + 1].toInt() shl 8)).toShort().toInt()

private fun base64Of(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

private fun ShortArray.toIntArray() = IntArray(size) { this[it].toInt() }
