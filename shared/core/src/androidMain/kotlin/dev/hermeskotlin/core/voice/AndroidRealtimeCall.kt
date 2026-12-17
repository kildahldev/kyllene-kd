package dev.hermeskotlin.core.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import kotlinx.coroutines.channels.ReceiveChannel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * An ElevenLabs Realtime call's device side on Android, without WebRTC: the socket ([RealtimeSocket]), the call
 * microphone ([MediaRecorder.AudioSource.VOICE_COMMUNICATION] with the phone's echo canceller and noise suppressor on
 * it) and the voice played as a call ([AudioAttributes.USAGE_VOICE_COMMUNICATION]), so the echo canceller has what
 * the speaker plays to take out of what the microphone hears. Routing and Audio output are the GPT-Live call's.
 *
 * Unlike [AndroidLiveCall], this leaves echo cancelling to the phone: there is no WebRTC audio processing here. Some
 * phones' cancellers go half-duplex on the speaker and all but mute the microphone while the voice talks, which makes
 * cutting in harder there; a headset avoids it.
 */
class AndroidRealtimeCall(context: Context, private val socket: RealtimeSocket) : RealtimeCall {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val routing = LiveCallRouting(audioManager, context.applicationContext)
    override val audioOutput: LiveAudioOutput? get() = routing.output
    override val events: ReceiveChannel<String> get() = socket.events

    private val lock = Any()
    @Volatile private var closed = false
    @Volatile private var muted = false
    @Volatile private var micLevel = 0f
    private var record: AudioRecord? = null
    private val effects = ArrayList<AudioEffect>(2)
    private var track: AudioTrack? = null
    private var micThread: Thread? = null
    private var speakerThread: Thread? = null
    private val queue = LinkedBlockingQueue<ByteArray>()

    // Playback accounting, under [lock]: frames heard before the last flush, the track's head then, and frames
    // written since.
    private var heardBefore = 0L
    private var headAtFlush = 0L
    private var writtenSinceFlush = 0L
    /** Counts flushes, so a write in progress stops at one. */
    private var flushes = 0L
    @Volatile private var loudAt = 0L

    override suspend fun connect(url: String, protocols: List<String>, onMicFrame: (ByteArray) -> Unit) {
        routing.route()
        try {
            socket.connect(url, protocols)
            if (closed) return
            openSpeaker()
            openMicrophone(onMicFrame)
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    override fun closeCode(): Int? = socket.closeCode()

    override fun send(event: String) = !closed && socket.send(event)

    override fun play(pcm: ByteArray) {
        if (!closed && pcm.isNotEmpty()) queue.offer(pcm)
    }

    override fun flushPlayback() {
        synchronized(lock) { flushLocked() }
    }

    private fun flushLocked() {
        queue.clear()
        val track = track ?: return
        val head = head(track)
        runCatching {
            track.pause()
            track.flush()
        }
        heardBefore += (head - headAtFlush).coerceIn(0, writtenSinceFlush)
        writtenSinceFlush = 0
        flushes++
        // Some versions reset the head on a flush, some don't: it's measured from wherever it now stands.
        headAtFlush = head(track)
        loudAt = 0
        runCatching { track.play() }
    }

    override fun playedMs(): Long = synchronized(lock) {
        val track = track ?: return@synchronized heardBefore / FRAMES_PER_MS
        (heardBefore + (head(track) - headAtFlush).coerceIn(0, writtenSinceFlush)) / FRAMES_PER_MS
    }

    override fun speaking(): Boolean {
        val pending = synchronized(lock) {
            val track = track
            track != null && head(track) - headAtFlush < writtenSinceFlush
        }
        val now = System.currentTimeMillis()
        if (pending) loudAt = now
        return pending || now - loudAt < SPEAKING_HANGOVER_MS
    }

    override fun micLevel(): Float = if (muted) 0f else micLevel

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        if (muted) micLevel = 0f
    }

    override fun close() {
        if (closed) return
        closed = true
        socket.close()
        speakerThread?.interrupt()
        queue.clear()
        // Stopping ends the microphone thread's read; it's let go only once that thread is out of it.
        val recording = synchronized(lock) { record.also { record = null } }
        recording?.let { runCatching { it.stop() } }
        micThread?.let { runCatching { it.join(MIC_STOP_MS) } }
        recording?.let {
            effects.forEach { effect -> runCatching { effect.release() } }
            effects.clear()
            it.release()
        }
        synchronized(lock) {
            track?.let {
                runCatching {
                    it.pause()
                    it.flush()
                }
                it.release()
            }
            track = null
        }
        routing.unroute()
    }

    private fun openSpeaker() {
        val minBuffer = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            // A small buffer: the voice arrives faster than it plays and waits in [queue], where a flush drops it at
            // once; only what the track holds plays on after a cut, a fraction of a second.
            .setBufferSizeInBytes(maxOf(minBuffer, SAMPLE_RATE * 2 / 5))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            error("The speaker isn't available.")
        }
        synchronized(lock) {
            this.track = track
            headAtFlush = head(track)
        }
        track.play()
        speakerThread = thread(name = "realtime-speaker", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                while (!closed) {
                    val chunk = queue.poll(POLL_MS, TimeUnit.MILLISECONDS) ?: continue
                    write(track, chunk)
                }
            } catch (_: InterruptedException) {
            }
        }
    }

    /** Writes [chunk] without blocking, so a flush meanwhile isn't held up; a flushed chunk's rest is dropped. */
    private fun write(track: AudioTrack, chunk: ByteArray) {
        var offset = 0
        // An odd byte can't be played: PCM16 frames are two.
        val usable = chunk.size - chunk.size % 2
        val generation = synchronized(lock) { flushes }
        while (offset < usable && !closed) {
            val n = synchronized(lock) {
                if (this.track !== track || flushes != generation) return
                val n = track.write(chunk, offset, usable - offset, AudioTrack.WRITE_NON_BLOCKING)
                if (n > 0) writtenSinceFlush += n / 2
                n
            }
            if (n < 0) return
            offset += n
            if (n == 0) Thread.sleep(WRITE_WAIT_MS)
        }
    }

    @SuppressLint("MissingPermission") // A call only starts once RECORD_AUDIO is granted.
    private fun openMicrophone(onMicFrame: (ByteArray) -> Unit) {
        // 24 kHz is what the vendor takes; a microphone that won't record at it is read at another rate and resampled.
        var opened: AudioRecord? = null
        var rate = SAMPLE_RATE
        for (candidate in RATES) {
            val minBuffer = AudioRecord.getMinBufferSize(candidate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuffer <= 0) continue
            val attempt = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    candidate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, candidate / 1000 * FRAME_MS * 2 * 4),
                )
            }.getOrNull() ?: continue
            if (attempt.state == AudioRecord.STATE_INITIALIZED) {
                opened = attempt
                rate = candidate
                break
            }
            attempt.release()
        }
        val record = opened ?: error("The microphone isn't available.")
        synchronized(lock) {
            if (closed) {
                record.release()
                return
            }
            this.record = record
            // The phone's echo canceller takes the voice out of what the microphone hears; one that won't switch on is
            // done without.
            if (AcousticEchoCanceler.isAvailable()) runCatching { AcousticEchoCanceler.create(record.audioSessionId) }.getOrNull()?.let(effects::add)
            if (NoiseSuppressor.isAvailable()) runCatching { NoiseSuppressor.create(record.audioSessionId) }.getOrNull()?.let(effects::add)
            effects.forEach { runCatching { it.enabled = true } }
        }
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) error("The microphone isn't available.")
        val frame = ShortArray(rate / 1000 * FRAME_MS)
        micThread = thread(name = "realtime-microphone", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            while (!closed) {
                var filled = 0
                while (filled < frame.size && !closed) {
                    val read = runCatching { record.read(frame, filled, frame.size - filled) }.getOrDefault(-1)
                    if (read < 0) return@thread
                    filled += read
                }
                if (closed) break
                val pcm = if (rate == SAMPLE_RATE) frame else resample(frame, rate, SAMPLE_RATE)
                val bytes = pcm16Bytes(pcm)
                micLevel = if (muted) 0f else AndroidLiveCall.level(bytes)
                if (!muted) onMicFrame(bytes)
            }
        }
    }

    private fun head(track: AudioTrack): Long = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL

    internal companion object {
        const val SAMPLE_RATE = 24_000
        const val FRAMES_PER_MS = 24
        const val FRAME_MS = 20
        const val POLL_MS = 50L
        const val WRITE_WAIT_MS = 5L
        const val SPEAKING_HANGOVER_MS = 300L
        const val MIC_STOP_MS = 500L
        val RATES = listOf(24_000, 48_000, 16_000, 44_100)

        /** Linear resampling of mono 16-bit samples, good enough for speech the vendor transcribes. */
        fun resample(input: ShortArray, from: Int, to: Int): ShortArray {
            if (from == to || input.isEmpty()) return input
            val out = ShortArray(((input.size.toLong() * to) / from).toInt().coerceAtLeast(1))
            val step = from.toDouble() / to
            for (i in out.indices) {
                val at = i * step
                val j = at.toInt().coerceAtMost(input.size - 1)
                val next = (j + 1).coerceAtMost(input.size - 1)
                val t = at - j
                out[i] = (input[j] * (1 - t) + input[next] * t).toInt().toShort()
            }
            return out
        }

        fun pcm16Bytes(samples: ShortArray): ByteArray {
            val out = ByteArray(samples.size * 2)
            for (i in samples.indices) {
                val s = samples[i].toInt()
                out[2 * i] = (s and 0xFF).toByte()
                out[2 * i + 1] = (s shr 8 and 0xFF).toByte()
            }
            return out
        }
    }
}
