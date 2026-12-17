package dev.hermeskotlin.core.voice

import java.util.Base64
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue

class LinuxRealtimeAudioTest {
    @Test fun appendIsValidJsonCarryingTheBase64Pcm() {
        val audio = ByteArray(LINUX_REALTIME_FRAME_BYTES * 4) { (it * 7).toByte() }
        val event = Json.parseToJsonElement(LinuxRealtimeWire.append(audio)).jsonObject
        assertEquals("input_audio_buffer.append", event["type"]!!.jsonPrimitive.content)
        assertContentEquals(audio, Base64.getDecoder().decode(event["audio"]!!.jsonPrimitive.content))
        assertEquals("", Json.parseToJsonElement(LinuxRealtimeWire.KEEP_ALIVE).jsonObject["audio"]!!.jsonPrimitive.content)
    }

    @Test fun parseReadsTheFieldsTheCallActsOnAndToleratesTheRest() {
        // As observed from the service: GA audio deltas carry `delta`.
        val delta = LinuxRealtimeWire.parse("""{"type":"response.output_audio.delta","response_id":"resp_1","item_id":"item_1","output_index":0,"content_index":0,"delta":"AAEC","event_id":"evt_c_000010"}""")
        assertEquals("response.output_audio.delta", delta?.type)
        assertEquals("resp_1", delta?.responseId)
        assertEquals("AAEC", delta?.audio)
        assertEquals("AAEC", LinuxRealtimeWire.parse("""{"type":"response.audio.delta","audio":"AAEC"}""")?.audio)
        assertEquals("resp_2", LinuxRealtimeWire.parse("""{"type":"response.created","response":{"id":"resp_2","status":"in_progress"}}""")?.responseId)
        val started = LinuxRealtimeWire.parse("""{"type":"input_audio_buffer.speech_started","audio_start_ms":210,"item_id":"msg_000002"}""")
        assertEquals("input_audio_buffer.speech_started", started?.type)
        assertNull(started?.audio)
        assertNull(LinuxRealtimeWire.parse("not json"))
        assertNull(LinuxRealtimeWire.parse("[1,2]"))
        assertNull(LinuxRealtimeWire.parse("""{"delta":"AAEC"}"""))
        assertNull(LinuxRealtimeWire.parse("""{"type":7}"""))
        assertNull(LinuxRealtimeWire.parse("""{"type":"x","delta":{"nested":true}}""")?.audio)
    }

    @Test fun audioDecodesBase64AndRejectsGarbage() {
        assertContentEquals(byteArrayOf(0, 1, 2), LinuxRealtimeWire.audio("AAEC"))
        assertNull(LinuxRealtimeWire.audio("not base64!"))
    }

    @Test fun protocolsCarryTheTokenAndRefuseOnesThatCouldntBeAHeaderValue() {
        assertEquals(listOf("realtime", "openai-insecure-api-key.ek_abc.DEF-1"), LinuxRealtimeWire.protocols("ek_abc.DEF-1"))
        for (bad in listOf("", "a b", "a,b", "a\r\nX-Injected: 1", "tök")) {
            val failure = assertFailsWith<IllegalArgumentException> { LinuxRealtimeWire.protocols(bad) }
            assertEquals("The voice service's token isn't valid.", failure.message)
        }
    }

    @Test fun chunkerEmits40msChunksAcrossFrameBoundaries() {
        val chunker = LinuxRealtimeChunker()
        val chunks = mutableListOf<ByteArray>()
        val input = ByteArray(LINUX_REALTIME_FRAME_BYTES * 9) { it.toByte() }
        // Odd-sized pieces, as a resampled device might deliver.
        var offset = 0
        for (size in listOf(100, 1000, 7, LINUX_REALTIME_FRAME_BYTES * 3, 1)) {
            chunker.add(input.copyOfRange(offset, offset + size)) { chunks += it }
            offset += size
        }
        chunker.add(input.copyOfRange(offset, input.size)) { chunks += it }
        assertEquals(2, chunks.size)
        assertTrue(chunks.all { it.size == LINUX_REALTIME_FRAME_BYTES * 4 })
        assertContentEquals(input.copyOf(LINUX_REALTIME_FRAME_BYTES * 8), chunks[0] + chunks[1])
        chunker.clear()
        chunker.add(ByteArray(LINUX_REALTIME_FRAME_BYTES * 3)) { chunks += it }
        assertEquals(2, chunks.size)
    }

    @Test fun playbackJoinsDeltasSplitMidSample() {
        val playback = LinuxRealtimePlayback()
        val audio = pcm16(1000, -2000, 3000)
        playback.add(audio.copyOfRange(0, 3))
        playback.add(audio.copyOfRange(3, 6))
        val out = ByteArray(6)
        playback.fill(out, LINUX_REALTIME_RATE, 1, 0)
        assertContentEquals(audio, out)
    }

    @Test fun playbackFlushIsImmediateAndSilenceFollows() {
        val playback = LinuxRealtimePlayback()
        playback.add(pcm16(*IntArray(48_000) { 1234 }))
        val out = ByteArray(20)
        playback.fill(out, LINUX_REALTIME_RATE, 1, 0)
        assertEquals(1234, sample16(out, 0))
        assertTrue(playback.speaking(1))
        playback.flush()
        playback.fill(out, LINUX_REALTIME_RATE, 1, 2)
        assertTrue(out.all { it == 0.toByte() })
        assertFalse(playback.speaking(3))
    }

    @Test fun playbackIsBoundedAndKeepsSpeakingBrieflyAfterTheLastSample() {
        val playback = LinuxRealtimePlayback(maxSamples = 10)
        assertTrue(playback.add(pcm16(*IntArray(8) { 1 })))
        assertFalse(playback.add(pcm16(*IntArray(3) { 1 })))
        val out = ByteArray(40)
        playback.fill(out, LINUX_REALTIME_RATE, 1, 1_000)
        assertTrue(playback.speaking(1_200))
        assertFalse(playback.speaking(1_400))
        // Room again once played.
        assertTrue(playback.add(pcm16(*IntArray(10) { 1 })))
    }

    @Test fun playbackResamplesToTheDevicesRate() {
        val playback = LinuxRealtimePlayback()
        playback.add(pcm16(*IntArray(LINUX_REALTIME_RATE / 100) { (8000 * sin(2 * PI * 440 * it / LINUX_REALTIME_RATE)).toInt() }))
        // 44.1 kHz stereo: 10 ms of 24 kHz becomes 441 frames, the same tone.
        val out = ByteArray(441 * 2 * 2)
        playback.fill(out, 44_100, 2, 0)
        for (frame in 1 until 440) {
            val expected = 8000 * sin(2 * PI * 440 * frame / 44_100.0)
            assertTrue(kotlin.math.abs(sample16(out, frame * 2) - expected) < 120, "frame $frame")
            assertEquals(sample16(out, frame * 2), sample16(out, frame * 2 + 1))
        }
    }

    @Test fun levelMatchesTheRecordersScale() {
        assertEquals(0f, linuxRealtimeLevel(ByteArray(0)))
        assertEquals(0f, linuxRealtimeLevel(pcm16(0, 0, 0)))
        assertEquals(1f, linuxRealtimeLevel(pcm16(*IntArray(10) { 20_000 })))
        assertTrue(linuxRealtimeLevel(pcm16(*IntArray(10) { 2_000 })) in 0.1f..0.3f)
    }

    /** The bundled native library: WebRTC's AEC3 on raw PCM, no peer connection. Skipped where it can't load. */
    @Test fun echoProcessorRemovesTheSpeakersEchoAndConvertsTo24kMono() {
        val processor = try { LinuxRealtimeWebRtcEcho() } catch (failure: Throwable) {
            assumeTrue("webrtc-java's native library isn't loadable here: $failure", false); return
        }
        processor.use {
            val random = Random(1)
            val far = ShortArray(48_000 * 10) { (random.nextDouble(-1.0, 1.0) * 6000 * (0.6 + 0.4 * sin(it / 4800.0))).toInt().toShort() }
            val delay = 60 * 48
            var echoIn = 0.0; var echoOut = 0.0
            for (frame in 0 until far.size / 480) {
                val render = ByteArray(960 * 2)
                for (index in 0 until 480) {
                    val value = far[frame * 480 + index].toInt()
                    for (channel in 0..1) { render[(index * 2 + channel) * 2] = value.toByte(); render[(index * 2 + channel) * 2 + 1] = (value shr 8).toByte() }
                }
                processor.render(render, 48_000, 2)
                val capture = pcm16(*IntArray(480) { index -> (frame * 480 + index - delay).let { if (it >= 0) far[it] / 2 else 0 } })
                val out = processor.capture(PcmFrame(capture, 48_000, 1))
                assertEquals(LINUX_REALTIME_FRAME_BYTES, out.size)
                if (frame >= 600) {
                    echoIn += energy(capture) / 2 // per 24 kHz sample, to compare with the output
                    echoOut += energy(out)
                }
            }
            val attenuation = 10 * log10(echoIn / (echoOut + 1))
            assertTrue(attenuation > 20, "Echo attenuated by only $attenuation dB")
        }
    }

    @Test fun echoProcessorRejectsFramesThatArentTenMilliseconds() {
        val processor = try { LinuxRealtimeWebRtcEcho() } catch (failure: Throwable) {
            assumeTrue("webrtc-java's native library isn't loadable here: $failure", false); return
        }
        processor.use {
            assertFailsWith<IllegalStateException> { it.capture(PcmFrame(ByteArray(100), 48_000, 1)) }
            assertFailsWith<IllegalStateException> { it.capture(PcmFrame(ByteArray(880), 44_100, 1)) }
            // A 44.1 kHz device does deliver whole 10 ms frames (441 samples).
            assertEquals(LINUX_REALTIME_FRAME_BYTES, it.capture(PcmFrame(ByteArray(441 * 2 * 2), 44_100, 2)).size)
            // Odd render sizes are skipped, not fatal.
            it.render(ByteArray(100), 48_000, 2)
        }
    }

    private fun energy(pcm: ByteArray): Double {
        var sum = 0.0
        for (index in 0 until pcm.size / 2) { val value = sample16(pcm, index).toDouble(); sum += value * value }
        return sum
    }
}

private fun pcm16(vararg samples: Int): ByteArray =
    ByteArray(samples.size * 2).also { samples.forEachIndexed { index, value -> it[index * 2] = value.toByte(); it[index * 2 + 1] = (value shr 8).toByte() } }

private fun sample16(bytes: ByteArray, index: Int): Int = ((bytes[index * 2].toInt() and 255) or (bytes[index * 2 + 1].toInt() shl 8)).toShort().toInt()
