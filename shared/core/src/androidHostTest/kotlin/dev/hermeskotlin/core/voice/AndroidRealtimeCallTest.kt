package dev.hermeskotlin.core.voice

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class AndroidRealtimeCallTest {

    @Test
    fun aMicrophoneAtAnotherRateIsResampledTo24Khz() {
        // 20 ms at 48 kHz is 20 ms at 24 kHz.
        val frame = ShortArray(960) { (it % 100).toShort() }
        assertEquals(480, AndroidRealtimeCall.resample(frame, 48_000, 24_000).size)
        assertEquals(480, AndroidRealtimeCall.resample(ShortArray(320), 16_000, 24_000).size)
        // At the vendor's rate it's left alone.
        assertContentEquals(frame, AndroidRealtimeCall.resample(frame, 24_000, 24_000))
        // A ramp stays a ramp.
        val up = AndroidRealtimeCall.resample(shortArrayOf(0, 100, 200, 300), 16_000, 24_000)
        assertEquals(0, up.first().toInt())
        assertEquals(up.sorted(), up.toList())
    }

    @Test
    fun samplesGoOutAsLittleEndianPcm16() {
        assertContentEquals(byteArrayOf(0x34, 0x12, 0xFF.toByte(), 0xFF.toByte()), AndroidRealtimeCall.pcm16Bytes(shortArrayOf(0x1234, -1)))
    }
}
