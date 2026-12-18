package dev.hermeskotlin.core.voice

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * An ElevenLabs Realtime call's device side on the desktop: the socket, the microphone and the speaker, and nothing of
 * the protocol, which [RealtimeLiveSession] speaks over it (as over Android's [RealtimeCall]). 24 kHz mono PCM16 both
 * ways.
 *
 * The microphone goes through WebRTC's echo cancelling, noise suppression and gain, with what the speaker plays as
 * the echo reference, so the voice doesn't hear itself on laptop speakers; it reaches the session in 40 ms chunks.
 * The socket is OkHttp's ([LinuxRealtimeOkHttpSockets]): no gateway credentials, no redirects, pings. One call per
 * instance.
 */
internal class LinuxRealtimeCall(
    private val sockets: LinuxRealtimeSockets = LinuxRealtimeOkHttpSockets,
    private val microphone: () -> Microphone = ::WebRtcMicrophone,
    private val speaker: () -> SpeechOutput = ::WebRtcSpeaker,
    private val processor: () -> LinuxRealtimeEcho = { LinuxRealtimeWebRtcEcho() },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : RealtimeCall {
    private val started = AtomicBoolean()
    /** Why the call ended; set once. */
    private val terminal = AtomicReference<Throwable?>()
    private val opened = CompletableDeferred<Unit>()
    @Volatile private var socket: LinuxRealtimeSocket? = null
    /** The server's close code, set before [events] closes; null when the call failed or dropped. */
    @Volatile private var code: Int? = null

    // Starting and releasing the devices never overlap: a close waits for a start in progress, then stops what it
    // opened. Device callbacks never take this lock.
    private val devices = Any()
    private var source: Microphone? = null
    private var output: SpeechOutput? = null
    private var echo: LinuxRealtimeEcho? = null
    private val closing = AtomicBoolean()
    private val releaseStarted = AtomicBoolean()
    private val released = CompletableFuture<Throwable?>()

    @Volatile private var onMicFrame: (ByteArray) -> Unit = {}
    private val chunker = LinuxRealtimeChunker()
    private val muted = AtomicBoolean()
    private val levels = LiveAudioLevels { nowMs() * 1_000_000 }
    private val playback = LinuxRealtimePlayback()

    // Server events: an unbounded hand-off from the socket thread, bounded by count and size, read by a pump that
    // gives them one by one to whoever reads [events].
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<String>(Channel.UNLIMITED)
    private val queuedChars = AtomicLong()
    private val queuedEvents = AtomicInteger()
    private val outgoing = Channel<String>()

    /**
     * Every text frame from the server, as raw JSON, in order. Closes without a cause when the call ends, however it
     * ends; [closeCode] then says how.
     */
    override val events: ReceiveChannel<String> = outgoing

    init {
        scope.launch {
            for (event in queue) {
                outgoing.send(event)
                queuedChars.addAndGet(-event.length.toLong())
                queuedEvents.decrementAndGet()
            }
            outgoing.close()
        }
    }

    private val listener = object : LinuxRealtimeSocketListener {
        override fun opened() { opened.complete(Unit) }
        override fun text(text: String) = received(text)
        override fun binary() = fail(IllegalStateException("The voice service sent an unsupported event."))
        // 1000 is also how the service ends a call at its time limit.
        override fun closed(code: Int, reason: String) = end(code)
        override fun failed(failure: Throwable, status: Int?) {
            // The client's message only: the underlying error stays out, so nothing of the request can reach a log.
            fail(IllegalStateException(when {
                status != null -> "The voice service refused the call (HTTP $status)."
                opened.isCompleted -> "The call lost its connection to the voice service."
                else -> "Couldn't connect to the voice service."
            }))
        }
    }

    /**
     * Opens the microphone and speaker, then the socket to [url] with [protocols] (one carries the token) as its
     * subprotocols. Returns once the socket is open; the session then sends its `session.update`. Microphone audio
     * goes to [onMicFrame] from the start, which holds what comes before that. Throws when the devices or the service
     * aren't available, and leaves nothing open behind.
     */
    override suspend fun connect(url: String, protocols: List<String>, onMicFrame: (ByteArray) -> Unit) {
        check(started.compareAndSet(false, true)) { "This call has already started." }
        try {
            terminal.get()?.let { throw it }
            require(url.startsWith("wss://", ignoreCase = true)) { "The voice service's address isn't a secure WebSocket." }
            checkLinuxRealtimeProtocols(protocols)
            this.onMicFrame = onMicFrame
            withTimeout(CONNECT_TIMEOUT_MS) {
                // Not interruptible: an interrupt while webrtc-java extracts its native library would break audio
                // until the app restarts. A close meanwhile is seen once the start returns.
                withContext(Dispatchers.IO) { startAudio() }
                terminal.get()?.let { throw it }
                socket = sockets.open(url, protocols, listener)
                // A close that came while the socket was being made must still reach it.
                if (terminal.get() != null) socket?.cancel()
                opened.await()
            }
            terminal.get()?.let { throw it }
        } catch (caught: Throwable) {
            val callerCancellation = try { currentCoroutineContext().ensureActive(); null }
                catch (cancelled: CancellationException) { cancelled }
            val primary = terminal.get() ?: caught
            val failure = callerCancellation
                ?: if (primary is IllegalArgumentException) primary
                else IllegalStateException(if (primary is TimeoutCancellationException) "The call took too long to connect." else primary.message, primary)
            withContext(NonCancellable + Dispatchers.IO) { close() }
            throw failure
        }
    }

    override fun closeCode(): Int? = code

    /** Sends a client event as is; false when the socket isn't open or the call has ended. */
    override fun send(event: String): Boolean {
        if (terminal.get() != null || !opened.isCompleted) return false
        val open = socket ?: return false
        // A socket that refuses an event (closing, or 16 MiB behind) ends the call.
        return open.send(event).also { sent -> if (!sent) fail(IllegalStateException("The call lost its connection to the voice service.")) }
    }

    /** Queues the voice's audio after what's queued; the speaker reads it at its own rate. */
    override fun play(pcm: ByteArray) {
        if (terminal.get() == null) playback.add(pcm)
    }

    /** Stops the voice at once: everything queued is dropped. */
    override fun flushPlayback() = playback.flush()

    /** What the speaker has been handed since the call began, in 24 kHz terms; flushed audio never was. */
    override fun playedMs(): Long = playback.playedSamples() / SAMPLES_PER_MS

    /** The voice is playing, or was until a moment ago. */
    override fun speaking(): Boolean = terminal.get() == null && playback.speaking(nowMs())

    /** The microphone's level after echo cancelling, 0..1; 0 while muted. */
    override fun micLevel(): Float = levels.micLevel()

    /** A muted call keeps the microphone open (the echo canceller keeps learning) but passes none of it on. */
    override fun setMuted(muted: Boolean) {
        if (terminal.get() != null) return
        this.muted.set(muted)
        levels.mute(muted)
    }

    /**
     * Hangs up and frees the socket, microphone and speaker, waiting for the devices to stop. Safe to call more than
     * once, and from any thread but a device callback's.
     */
    override fun close() {
        terminal.compareAndSet(null, CancellationException("The call was closed."))
        if (closing.compareAndSet(false, true)) {
            // A socket that never opened is cut off: a close frame would wait for the handshake to finish.
            val neverOpened = opened.completeExceptionally(checkNotNull(terminal.get()))
            levels.close()
            playback.flush()
            scope.cancel()
            queue.cancel()
            outgoing.close()
            socket?.let { if (neverOpened) it.cancel() else try { it.close(NORMAL_CLOSURE, "closed") } catch (_: Exception) { it.cancel() } }
            if (releaseStarted.compareAndSet(false, true)) releaseDevices()
        }
        // A device that wouldn't stop is let go of: the call is over either way.
        released.join()
    }

    private fun startAudio() {
        synchronized(devices) {
            fun live() { terminal.get()?.let { throw it } }
            try {
                live()
                val processing = processor()
                echo = processing
                live()
                // Owned before they start, so a start that fails half-way is still stopped.
                val speaking = speaker()
                output = speaking
                speaking.start({ bytes, rate, channels -> render(processing, bytes, rate, channels) }, ::fail)
                live()
                val listening = microphone()
                source = listening
                listening.start({ frame -> captured(processing, frame) }, ::fail)
            } catch (failure: Throwable) {
                if (failure === terminal.get()) throw failure
                throw IllegalStateException("The call's microphone or speaker isn't available.", failure)
            }
        }
    }

    /** The speaker's device thread: the queued voice, which is also the echo canceller's reference. */
    private fun render(processing: LinuxRealtimeEcho, bytes: ByteArray, rate: Int, channels: Int) {
        playback.fill(bytes, rate, channels, nowMs())
        processing.render(bytes, rate, channels)
    }

    /** The microphone's device thread: one 10 ms frame. */
    private fun captured(processing: LinuxRealtimeEcho, frame: PcmFrame) {
        if (terminal.get() != null) return
        val pcm = try { processing.capture(frame) } catch (failure: Exception) { fail(failure); return }
        levels.update(linuxRealtimeLevel(pcm).toDouble(), null)
        if (muted.get()) { chunker.clear(); return }
        chunker.add(pcm) { chunk -> onMicFrame(chunk) }
    }

    /** The socket's thread: one server event, passed on as it came. */
    private fun received(text: String) {
        if (terminal.get() != null) return
        if (text.length > MAX_EVENT_CHARS) { fail(IllegalStateException("The voice service sent an event that's too large.")); return }
        // Bound what waits for the reader by size as well as by count: a reader that stops ends the call.
        if (queuedChars.addAndGet(text.length.toLong()) > MAX_QUEUED_CHARS || queuedEvents.incrementAndGet() > MAX_QUEUED_EVENTS) {
            fail(IllegalStateException("The call's event queue is full.")); return
        }
        queue.trySend(text)
    }

    /**
     * The call failed (lost connection, a device, a reader that stopped): [events] ends at once with no code, which
     * the session reads as a lost connection, and the devices are released off this (device) thread.
     */
    private fun fail(failure: Throwable) {
        if (!terminal.compareAndSet(null, failure)) return
        opened.completeExceptionally(failure)
        levels.close()
        playback.flush()
        // Withdraws events the reader hasn't taken yet: the end is the next thing it sees.
        scope.cancel()
        queue.cancel()
        outgoing.close()
        socket?.cancel()
        releaseLater()
    }

    /** The server closed the socket with [closeCode]: the reader gets what's queued, then the end. */
    private fun end(closeCode: Int) {
        if (!terminal.compareAndSet(null, IllegalStateException("The voice service ended the call (code $closeCode)."))) return
        code = closeCode
        opened.completeExceptionally(checkNotNull(terminal.get()))
        levels.close()
        playback.flush()
        queue.close()
        releaseLater()
    }

    private fun releaseLater() {
        if (!releaseStarted.compareAndSet(false, true)) return
        try { Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable { releaseDevices() }) }
        catch (failure: Throwable) { released.complete(failure) }
    }

    /** Stops the microphone and speaker (each waits for its device thread), then frees the echo canceller. */
    private fun releaseDevices() {
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try { action() } catch (caught: Throwable) { failure?.addSuppressed(caught) ?: run { failure = caught } }
        }
        try {
            synchronized(devices) {
                attempt { source?.close() }
                attempt { output?.close() }
                attempt { echo?.close() }
                source = null; output = null; echo = null
            }
        } finally { released.complete(failure) }
    }

    companion object {
        const val NORMAL_CLOSURE = 1000
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val MAX_EVENT_CHARS = 4 * 1024 * 1024
        const val MAX_QUEUED_EVENTS = 4096
        const val MAX_QUEUED_CHARS = 32L * 1024 * 1024
        private const val SAMPLES_PER_MS = LINUX_REALTIME_RATE / 1000
    }
}
