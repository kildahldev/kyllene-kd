package dev.hermeskotlin.core.voice

import dev.onvoid.webrtc.media.audio.AudioProcessing
import dev.onvoid.webrtc.media.audio.AudioProcessingConfig
import dev.onvoid.webrtc.media.audio.AudioProcessingStreamConfig
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The realtime voice's audio both ways: 16-bit little-endian mono PCM at 24 kHz. */
internal const val LINUX_REALTIME_RATE = 24_000

/** 10 ms of realtime audio in bytes. */
internal const val LINUX_REALTIME_FRAME_BYTES = LINUX_REALTIME_RATE / 100 * 2

/**
 * Turns the microphone's 10 ms frames into realtime audio, taking what the speaker plays as the echo reference.
 * Capture and render run on their own device threads.
 */
internal interface LinuxRealtimeEcho : AutoCloseable {
    /** One 10 ms frame at the device's rate and channels in; 10 ms of 24 kHz mono PCM16 out. */
    fun capture(frame: PcmFrame): ByteArray

    /** The 10 ms the speaker is about to play, at its own rate and channels. */
    fun render(bytes: ByteArray, sampleRate: Int, channels: Int)
}

/**
 * WebRTC's audio processing on raw PCM, without a peer connection: echo cancellation (AEC3), noise suppression, a
 * high-pass filter and digital gain, and the conversion to 24 kHz mono. The microphone's and the speaker's device
 * modules are separate (a module has one audio callback), so the echo path's delay is left to AEC3's own estimator.
 * Close it only after both devices have stopped calling it.
 */
internal class LinuxRealtimeWebRtcEcho(private val echoCancellation: Boolean = true) : LinuxRealtimeEcho {
    private val apm = AudioProcessing()
    private val output = AudioProcessingStreamConfig(LINUX_REALTIME_RATE, 1)
    // Each is used only on its own device thread.
    private var captureConfig: AudioProcessingStreamConfig? = null
    private var renderConfig: AudioProcessingStreamConfig? = null
    private var renderScratch = ByteArray(0)

    init {
        try {
            apm.applyConfig(AudioProcessingConfig().apply {
                echoCanceller.enabled = echoCancellation
                noiseSuppression.enabled = true
                noiseSuppression.level = AudioProcessingConfig.NoiseSuppression.Level.MODERATE
                highPassFilter.enabled = true
                // Digital gain only: the system's microphone volume is left alone.
                gainControllerDigital.enabled = true
                gainControllerDigital.adaptiveDigital.enabled = true
            })
        } catch (failure: Throwable) {
            try { apm.dispose() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    override fun capture(frame: PcmFrame): ByteArray {
        check(tenMilliseconds(frame.bytes.size, frame.sampleRate, frame.channels)) { "The microphone returned an unsupported audio format." }
        val input = captureConfig?.takeIf { it.sampleRate == frame.sampleRate && it.channels == frame.channels }
            ?: AudioProcessingStreamConfig(frame.sampleRate, frame.channels).also { captureConfig = it }
        // Required with echo cancellation on, and only then. AEC3 finds the real delay itself.
        if (echoCancellation) apm.setStreamDelayMs(STREAM_DELAY_MS)
        val out = ByteArray(apm.getTargetBufferSize(input, output))
        val code = apm.processStream(frame.bytes, input, output, out)
        check(code == 0) { "The microphone's audio couldn't be processed ($code)." }
        return out.copyOf(LINUX_REALTIME_FRAME_BYTES)
    }

    override fun render(bytes: ByteArray, sampleRate: Int, channels: Int) {
        // The echo reference must be whole 10 ms frames; a device that pulls other sizes plays without one.
        if (!echoCancellation || !tenMilliseconds(bytes.size, sampleRate, channels)) return
        val config = renderConfig?.takeIf { it.sampleRate == sampleRate && it.channels == channels }
            ?: AudioProcessingStreamConfig(sampleRate, channels).also { renderConfig = it }
        if (renderScratch.size < bytes.size) renderScratch = ByteArray(bytes.size)
        // A refused reference frame only weakens the echo cancelling for 10 ms; the call goes on.
        apm.processReverseStream(bytes, config, config, renderScratch)
    }

    override fun close() = apm.dispose()

    private fun tenMilliseconds(size: Int, sampleRate: Int, channels: Int) =
        sampleRate in 8_000..192_000 && sampleRate % 100 == 0 && channels in 1..2 && size == sampleRate / 100 * channels * 2

    private companion object {
        const val STREAM_DELAY_MS = 50
    }
}

/**
 * The voice's audio waiting for the speaker, read at the speaker's own rate. The service sends a reply much faster
 * than it plays, so all of it queues here, up to [maxSamples]. One lock: the socket thread adds and flushes, the
 * speaker's thread reads.
 */
internal class LinuxRealtimePlayback(private val maxSamples: Int = LINUX_REALTIME_RATE * 180) {
    private val chunks = ArrayDeque<ShortArray>()
    private var playing: ShortArray? = null
    private var position = 0.0
    private var queued = 0
    /** Samples of chunks played to the end, or as far as a flush let them. */
    private var played = 0L
    // A delta can end mid-sample; its first byte waits for the next one.
    private var carry = -1
    private var soundAt: Long? = null

    /** Queues PCM16 audio; false when it doesn't fit and was dropped. */
    @Synchronized fun add(pcm: ByteArray): Boolean {
        val bytes = if (carry >= 0) byteArrayOf(carry.toByte()) + pcm else pcm
        carry = if (bytes.size % 2 == 1) bytes.last().toInt() and 255 else -1
        val count = bytes.size / 2
        if (count == 0) return true
        if (queued.toLong() + count > maxSamples) { carry = -1; return false }
        chunks.addLast(ShortArray(count) { ((bytes[it * 2].toInt() and 255) or (bytes[it * 2 + 1].toInt() shl 8)).toShort() })
        queued += count
        return true
    }

    /** Drops everything queued at once; the speaker plays silence from its next pull. */
    @Synchronized fun flush() {
        played += playingSamples()
        chunks.clear()
        playing = null
        position = 0.0
        queued = 0
        carry = -1
        soundAt = null
    }

    /** Fills a speaker pull (16-bit, the device's rate and channels): queued audio, then silence. */
    @Synchronized fun fill(bytes: ByteArray, sampleRate: Int, channels: Int, now: Long) {
        bytes.fill(0)
        if (sampleRate <= 0 || channels !in 1..2) return
        val frames = bytes.size / (2 * channels)
        val step = LINUX_REALTIME_RATE.toDouble() / sampleRate
        var audible = false
        for (written in 0 until frames) {
            val sample = next(step) ?: break
            if (sample != 0) audible = true
            for (channel in 0 until channels) {
                val at = (written * channels + channel) * 2
                bytes[at] = sample.toByte()
                bytes[at + 1] = (sample shr 8).toByte()
            }
        }
        if (audible) soundAt = now
    }

    /** Audio is queued, or the speaker played some within the last [holdMs] (its own buffer is still playing it). */
    @Synchronized fun speaking(now: Long, holdMs: Long = 300): Boolean =
        playing != null || chunks.isNotEmpty() || soundAt?.let { now - it in 0 until holdMs } == true

    /** 24 kHz samples handed to the speaker since this began; what a flush dropped unplayed doesn't count. */
    @Synchronized fun playedSamples(): Long = played + playingSamples()

    /** How far into the chunk being played the speaker is. */
    private fun playingSamples(): Int = playing?.let { minOf(position.toInt(), it.size) } ?: 0

    /** Steps through the queue at the speaker's rate, interpolating between neighbouring samples. */
    private fun next(step: Double): Int? {
        while (true) {
            val pcm = playing
            if (pcm != null) {
                if (position < pcm.size) {
                    val index = position.toInt()
                    val a = pcm[index].toInt()
                    val b = if (index + 1 < pcm.size) pcm[index + 1].toInt() else chunks.firstOrNull()?.get(0)?.toInt() ?: a
                    val sample = a + (b - a) * (position - index)
                    position += step
                    return sample.roundToInt()
                }
                position -= pcm.size
                queued -= pcm.size
                played += pcm.size
                playing = null
            }
            playing = chunks.removeFirstOrNull() ?: return null
        }
    }
}

/** Gathers the microphone's 10 ms frames into 40 ms chunks, one append each. Used on the microphone's thread only. */
internal class LinuxRealtimeChunker(private val chunkBytes: Int = LINUX_REALTIME_FRAME_BYTES * 4) {
    private val buffer = ByteArray(chunkBytes)
    private var size = 0

    fun add(pcm: ByteArray, emit: (ByteArray) -> Unit) {
        var offset = 0
        while (offset < pcm.size) {
            val count = min(chunkBytes - size, pcm.size - offset)
            pcm.copyInto(buffer, size, offset, offset + count)
            size += count
            offset += count
            if (size == chunkBytes) {
                size = 0
                emit(buffer.copyOf())
            }
        }
    }

    fun clear() { size = 0 }
}

/** The level of PCM16 audio, 0..1, scaled as the voice recorder's. */
internal fun linuxRealtimeLevel(pcm: ByteArray): Float {
    val count = pcm.size / 2
    if (count == 0) return 0f
    var sum = 0.0
    for (index in 0 until count) {
        val sample = ((pcm[index * 2].toInt() and 255) or (pcm[index * 2 + 1].toInt() shl 8)).toShort().toDouble()
        sum += sample * sample
    }
    return (sqrt(sum / count) / 256.0 / 42.0).coerceAtMost(1.0).toFloat()
}
