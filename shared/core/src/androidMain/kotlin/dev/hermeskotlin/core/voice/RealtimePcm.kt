package dev.hermeskotlin.core.voice

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Linear resampling of a stream of mono 16-bit samples, chunk by chunk: unlike [AndroidRealtimeCall.resample], a
 * chunk's first samples are interpolated from the last one before it, so 10 ms chunks join up without clicks. That
 * delays the stream by one input sample, and in return each chunk gives its full share at once (240 samples at
 * 24 kHz make 480 at 48 kHz), so nothing waits for the next chunk. Good enough for speech. One thread at a time.
 */
internal class PcmResampler(val from: Int, val to: Int) {
    /** Where the next output sample falls, in 1/[to]ths of an input sample from the next chunk's first: exact, so
     *  chunks of any size give the same samples as the whole stream at once. */
    private var position = 0L
    private var last: Short = 0

    fun process(input: ShortArray): ShortArray {
        if (from == to || input.isEmpty()) return input
        val size = input.size
        val end = size.toLong() * to
        val out = ShortArray(((end - position) / from).toInt() + 2)
        var count = 0
        while (position < end) {
            // One sample late: between the sample before this point and the one at it.
            val at = position - to
            val i = Math.floorDiv(at, to.toLong()).toInt()
            val t = (at - i.toLong() * to).toDouble() / to
            val a = if (i < 0) last.toInt() else input[i].toInt()
            val b = input[i + 1].toInt()
            out[count++] = (a + (b - a) * t).roundToInt().toShort()
            position += from
        }
        position -= end
        last = input[size - 1]
        return out.copyOf(count)
    }
}

/** Cuts a stream of samples into frames of [size], as the vendor takes them. One thread at a time. */
internal class PcmFramer(private val size: Int) {
    private val buffer = ShortArray(size)
    private var filled = 0

    fun push(samples: ShortArray, emit: (ShortArray) -> Unit) {
        var at = 0
        while (at < samples.size) {
            val n = min(size - filled, samples.size - at)
            samples.copyInto(buffer, filled, at, at + n)
            filled += n
            at += n
            if (filled == size) {
                emit(buffer.copyOf())
                filled = 0
            }
        }
    }
}

/**
 * The voice waiting to be played, at [rate], for a speaker that pulls it in 10 ms steps at a rate of its own
 * ([pull]). It counts what it has handed to the speaker, so [playedMs] is what was played (silence padding and
 * flushed audio don't count), and [flush] drops everything not yet handed over at once. Thread-safe.
 */
internal class VoiceQueue(private val rate: Int = AndroidRealtimeCall.SAMPLE_RATE) {
    private val chunks = ArrayDeque<ShortArray>()
    /** Samples of the first chunk already taken. */
    private var head = 0
    private var queued = 0L
    private var played = 0L
    private var resampler: PcmResampler? = null
    /** Resampled samples not yet pulled: a step's worth at most. */
    private var spare = ShortArray(0)

    /** Queues little-endian PCM16; an odd last byte can't be played and is dropped. */
    @Synchronized
    fun offer(pcm: ByteArray) {
        val samples = ShortArray(pcm.size / 2) { (pcm[2 * it].toInt() and 0xFF or (pcm[2 * it + 1].toInt() shl 8)).toShort() }
        if (samples.isEmpty()) return
        chunks.addLast(samples)
        queued += samples.size
    }

    /** Some voice is still waiting to be played. */
    @Synchronized
    fun pending(): Boolean = queued > 0

    @Synchronized
    fun playedMs(): Long = played * 1000 / rate

    @Synchronized
    fun flush() {
        chunks.clear()
        head = 0
        queued = 0
        spare = ShortArray(0)
        // Its last sample is the voice that was cut: what follows starts from silence.
        resampler = null
    }

    /** The next [count] samples at [outRate] for the speaker, silence where there's no voice. */
    @Synchronized
    fun pull(count: Int, outRate: Int): ShortArray {
        val current = resampler?.takeIf { it.to == outRate } ?: PcmResampler(rate, outRate).also {
            resampler = it
            spare = ShortArray(0)
        }
        var ready = spare
        while (ready.size < count) ready += current.process(take(rate / 100))
        spare = ready.copyOfRange(count, ready.size)
        return ready.copyOf(count)
    }

    /** Takes [count] queued samples, padded with silence. */
    private fun take(count: Int): ShortArray {
        val out = ShortArray(count)
        var filled = 0
        while (filled < count) {
            val chunk = chunks.firstOrNull() ?: break
            val n = min(count - filled, chunk.size - head)
            chunk.copyInto(out, filled, head, head + n)
            filled += n
            head += n
            if (head == chunk.size) {
                chunks.removeFirst()
                head = 0
            }
        }
        queued -= filled
        played += filled
        return out
    }
}

/** A sample in WebRTC's float format (16-bit range) as a 16-bit one. */
internal fun floatS16ToShort(value: Float): Short = when {
    value.isNaN() -> 0
    value >= Short.MAX_VALUE -> Short.MAX_VALUE
    value <= Short.MIN_VALUE -> Short.MIN_VALUE
    else -> value.roundToInt().toShort()
}
