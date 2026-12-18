package dev.hermeskotlin.core.voice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RealtimePcmTest {

    @Test
    fun aStreamResampledIn10MsBlocksKeepsItsLength() {
        // WebRTC hands the microphone over in 10 ms blocks at its own rate; 24 kHz comes out, no sample lost or added.
        for (rate in listOf(16_000, 32_000, 48_000, 44_100)) {
            val resampler = PcmResampler(rate, 24_000)
            val total = (0 until 100).sumOf { resampler.process(ShortArray(rate / 100)).size }
            assertTrue(abs(total - 24_000) <= 1, "$rate Hz: $total samples for a second")
            // And back, as the voice goes to a speaker at that rate.
            val back = PcmResampler(24_000, rate)
            val played = (0 until 100).sumOf { back.process(ShortArray(240)).size }
            assertTrue(abs(played - rate) <= 1, "$rate Hz: $played samples played for a second")
        }
        assertEquals(240, PcmResampler(48_000, 24_000).process(ShortArray(480)).size)
        // Up, as the voice goes to the speaker.
        assertEquals(480, PcmResampler(24_000, 48_000).process(ShortArray(240)).size)
    }

    @Test
    fun blocksJoinWithoutAJump() {
        // A sine resampled in blocks is the same as resampled at once: no click where two blocks meet.
        val rate = 16_000
        val block = rate / 100
        val tone = ShortArray(rate / 10) { (10_000 * sin(2 * PI * 440 * it / rate)).toInt().toShort() }
        val whole = PcmResampler(rate, 24_000).process(tone)
        val blocks = PcmResampler(rate, 24_000)
        val joined = (0 until 10).flatMap { blocks.process(tone.copyOfRange(it * block, (it + 1) * block)).toList() }
        assertEquals(whole.size, joined.size)
        for (i in whole.indices) assertTrue(abs(whole[i] - joined[i]) <= 1, "sample $i: ${whole[i]} vs ${joined[i]}")
    }

    @Test
    fun theSameRateIsLeftAlone() {
        val samples = shortArrayOf(1, -2, 3)
        assertContentEquals(samples, PcmResampler(24_000, 24_000).process(samples))
    }

    @Test
    fun theFramerCutsIntoWholeFramesAndKeepsTheRest() {
        val framer = PcmFramer(480)
        val frames = mutableListOf<ShortArray>()
        // 10 ms blocks at 24 kHz make one 20 ms frame per two.
        framer.push(ShortArray(240) { 1 }, { frames.add(it) })
        assertEquals(0, frames.size)
        framer.push(ShortArray(240) { 2 }, { frames.add(it) })
        assertEquals(1, frames.size)
        assertEquals(1, frames[0].first().toInt())
        assertEquals(2, frames[0].last().toInt())
        // A long block makes several, and what's left waits for the next.
        framer.push(ShortArray(1_000) { 3 }, { frames.add(it) })
        assertEquals(3, frames.size)
        framer.push(ShortArray(440) { 4 }, { frames.add(it) })
        assertEquals(4, frames.size)
        assertEquals(3, frames[3].first().toInt())
        assertEquals(4, frames[3].last().toInt())
        assertTrue(frames.all { it.size == 480 })
    }

    @Test
    fun theQueueCountsOnlyWhatWasPlayed() {
        val queue = VoiceQueue()
        assertFalse(queue.pending())
        // 100 ms of voice, pulled by a 48 kHz speaker in 10 ms steps.
        queue.offer(pcm(ShortArray(2_400) { 1_000 }))
        assertTrue(queue.pending())
        repeat(4) { queue.pull(480, 48_000) }
        assertEquals(40, queue.playedMs())
        // A flush drops the rest at once: it never plays and never counts.
        queue.flush()
        assertFalse(queue.pending())
        val after = queue.pull(480, 48_000)
        assertTrue(after.all { it.toInt() == 0 }, "silence after a flush")
        assertEquals(40, queue.playedMs())
        // Silence while there's nothing to play doesn't count either.
        repeat(5) { queue.pull(480, 48_000) }
        assertEquals(40, queue.playedMs())
        // New voice plays on from there.
        queue.offer(pcm(ShortArray(480) { 500 }))
        repeat(3) { queue.pull(480, 48_000) }
        assertEquals(60, queue.playedMs())
        assertFalse(queue.pending())
    }

    @Test
    fun theQueuePlaysTheVoiceAtTheSpeakersRate() {
        val queue = VoiceQueue()
        queue.offer(pcm(ShortArray(240) { 8_000 }))
        // At 24 kHz it comes out as it went in, padded with silence.
        val same = queue.pull(480, 24_000)
        assertTrue(same.take(240).all { it.toInt() == 8_000 })
        assertTrue(same.drop(240).all { it.toInt() == 0 })
        // At 16 kHz a 10 ms step is 160 samples.
        val slow = VoiceQueue()
        slow.offer(pcm(ShortArray(2_400) { 8_000 }))
        val step = slow.pull(160, 16_000)
        assertEquals(160, step.size)
        assertTrue(step.drop(1).all { it.toInt() == 8_000 })
        assertEquals(10, slow.playedMs())
    }

    @Test
    fun anOddByteIsDropped() {
        val queue = VoiceQueue()
        queue.offer(byteArrayOf(0x10, 0x00, 0x7F))
        assertEquals(0x10, queue.pull(240, 24_000)[0].toInt())
        assertEquals(0, queue.playedMs())
        queue.offer(byteArrayOf(0x01))
        assertFalse(queue.pending())
    }

    @Test
    fun webRtcsFloatSamplesBecome16Bit() {
        assertEquals(0, floatS16ToShort(0.4f).toInt())
        assertEquals(1_234, floatS16ToShort(1_234.4f).toInt())
        assertEquals(-1_235, floatS16ToShort(-1_234.6f).toInt())
        assertEquals(Short.MAX_VALUE, floatS16ToShort(40_000f))
        assertEquals(Short.MIN_VALUE, floatS16ToShort(-40_000f))
        assertEquals(0, floatS16ToShort(Float.NaN).toInt())
    }

    private fun pcm(samples: ShortArray) = AndroidRealtimeCall.pcm16Bytes(samples)
}
