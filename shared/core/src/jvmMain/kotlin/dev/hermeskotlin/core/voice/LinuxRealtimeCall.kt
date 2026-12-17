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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * A live call with a voice that speaks the OpenAI Realtime protocol over a WebSocket (ElevenLabs Realtime): 24 kHz
 * mono PCM16 both ways. The call owns the audio: it sends the microphone as `input_audio_buffer.append`, plays
 * `response.output_audio.delta` and stops playing the moment `input_audio_buffer.speech_started` says the person
 * talks over the voice. Every event the server sends is also passed on, as it came, on [events]; what to say and
 * when is the caller's.
 *
 * The microphone goes through WebRTC's echo cancelling, noise suppression and gain, with what the speaker plays as
 * the echo reference, so the voice doesn't hear itself on laptop speakers. One call per instance.
 */
internal class LinuxRealtimeCall(
    private val sockets: LinuxRealtimeSockets = LinuxRealtimeOkHttpSockets,
    private val microphone: () -> Microphone = ::WebRtcMicrophone,
    private val speaker: () -> SpeechOutput = ::WebRtcSpeaker,
    private val processor: () -> LinuxRealtimeEcho = { LinuxRealtimeWebRtcEcho() },
    private val keepAliveMs: Long = KEEP_ALIVE_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : AutoCloseable {
    private val started = AtomicBoolean()
    /** Why the call ended; set once. */
    private val terminal = AtomicReference<Throwable?>()
    private val opened = CompletableDeferred<Unit>()
    @Volatile private var socket: LinuxRealtimeSocket? = null

    // Starting and releasing the devices never overlap: a close waits for a start in progress, then stops what it
    // opened. Device callbacks never take this lock.
    private val devices = Any()
    private var source: Microphone? = null
    private var output: SpeechOutput? = null
    private var echo: LinuxRealtimeEcho? = null
    private val closing = AtomicBoolean()
    private val releaseStarted = AtomicBoolean()
    private val released = CompletableFuture<Throwable?>()
    private val releaseReported = AtomicBoolean()

    // Microphone audio before the socket is open waits here, a little of it; then it goes out in order.
    private val pendingLock = Any()
    private var live = false
    private val pending = ArrayDeque<String>()
    private val chunker = LinuxRealtimeChunker()
    private val muted = AtomicBoolean()
    private val levels = LiveAudioLevels { nowMs() * 1_000_000 }
    private val lastSent = AtomicLong()

    private val playback = LinuxRealtimePlayback()
    // Responses whose audio was cut off: what still arrives of them isn't played.
    private val silenced = ArrayDeque<String>()
    private var currentResponse: String? = null

    // Server events: an unbounded hand-off from the socket thread, bounded by count and size, read by a pump that
    // gives them one by one to whoever reads [events].
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<String>(Channel.UNLIMITED)
    private val queuedChars = AtomicLong()
    private val queuedEvents = AtomicInteger()
    private val outgoing = Channel<String>()

    /** Every text frame from the server, as raw JSON, in order. Closes when the call ends, with its failure if any. */
    val events: ReceiveChannel<String> = outgoing

    init {
        scope.launch {
            try {
                for (event in queue) {
                    outgoing.send(event)
                    queuedChars.addAndGet(-event.length.toLong())
                    queuedEvents.decrementAndGet()
                }
                outgoing.close()
            } catch (cancelled: CancellationException) {
                // close() or fail() ended the call and closes [events] itself, with the reason.
                throw cancelled
            } catch (failure: Throwable) { outgoing.close(failure) }
        }
    }

    private val listener = object : LinuxRealtimeSocketListener {
        override fun opened() { opened.complete(Unit) }
        override fun text(text: String) = received(text)
        override fun binary() = fail(IllegalStateException("The voice service sent an unsupported event."))
        override fun closed(code: Int, reason: String) {
            // 1000 is also how the service ends a call at its time limit.
            if (code == NORMAL_CLOSURE) end() else fail(IllegalStateException("The voice service ended the call (code $code)."))
        }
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
     * Opens the microphone and speaker, then the socket to [url] with the short-lived [token] in its subprotocols.
     * Returns once the socket is open; the caller then sends its `session.update`. Throws when the devices or the
     * service aren't available, and leaves nothing open behind.
     */
    suspend fun connect(url: String, token: String) {
        check(started.compareAndSet(false, true)) { "This call has already started." }
        try {
            terminal.get()?.let { throw it }
            require(url.startsWith("wss://", ignoreCase = true)) { "The voice service's address isn't a secure WebSocket." }
            val protocols = LinuxRealtimeWire.protocols(token)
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
            lastSent.set(nowMs())
            synchronized(pendingLock) {
                live = true
                while (true) transmit(pending.removeFirstOrNull() ?: break)
            }
            if (keepAliveMs > 0) scope.launch { keepAlive() }
        } catch (caught: Throwable) {
            val callerCancellation = try { currentCoroutineContext().ensureActive(); null }
                catch (cancelled: CancellationException) { cancelled }
            val primary = terminal.get() ?: caught
            val failure = callerCancellation
                ?: if (primary is IllegalArgumentException) primary
                else IllegalStateException(if (primary is TimeoutCancellationException) "The call took too long to connect." else primary.message, primary)
            try { withContext(NonCancellable + Dispatchers.IO) { close() } }
            catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    /** Sends a client event as is; false when the socket isn't open or the call has ended. */
    fun send(event: String): Boolean {
        if (terminal.get() != null || !opened.isCompleted) return false
        return transmit(event)
    }

    /** The voice is playing, or was until a moment ago. */
    fun speaking(): Boolean = terminal.get() == null && playback.speaking(nowMs())

    /** The microphone's level after echo cancelling, 0..1; 0 while muted. */
    fun micLevel(): Float = levels.micLevel()

    /** A muted call keeps the microphone open (the echo canceller keeps learning) but sends none of it. */
    fun setMuted(muted: Boolean) {
        if (terminal.get() != null) return
        this.muted.set(muted)
        levels.mute(muted)
    }

    /** Stops the voice at once: what's queued is dropped, and the rest of the reply being played isn't played. */
    fun flushPlayback() {
        synchronized(silenced) {
            currentResponse?.let(::silence)
            playback.flush()
        }
    }

    /** Hangs up and frees the microphone and speaker. Safe to call more than once. */
    override fun close() {
        terminal.compareAndSet(null, CancellationException("The call was closed."))
        if (closing.compareAndSet(false, true)) {
            // A socket that never opened is cut off: a close frame would wait for the handshake to finish.
            val neverOpened = opened.completeExceptionally(checkNotNull(terminal.get()))
            levels.close()
            playback.flush()
            queue.cancel()
            outgoing.cancel()
            scope.cancel()
            socket?.let { if (neverOpened) it.cancel() else try { it.close(NORMAL_CLOSURE, "closed") } catch (_: Exception) { it.cancel() } }
            if (releaseStarted.compareAndSet(false, true)) releaseDevices()
        }
        released.join()?.let { failure ->
            // Reported once: a caller's `finally { close() }` mustn't replace the error connect already threw.
            if (releaseReported.compareAndSet(false, true)) throw IllegalStateException("The call's microphone or speaker couldn't stop.", failure)
        }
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
                speaking.start({ bytes, rate, channels -> play(processing, bytes, rate, channels) }, ::fail)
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
    private fun play(processing: LinuxRealtimeEcho, bytes: ByteArray, rate: Int, channels: Int) {
        playback.fill(bytes, rate, channels, nowMs())
        processing.render(bytes, rate, channels)
    }

    /** The microphone's device thread: one 10 ms frame. */
    private fun captured(processing: LinuxRealtimeEcho, frame: PcmFrame) {
        if (terminal.get() != null) return
        val pcm = try { processing.capture(frame) } catch (failure: Exception) { fail(failure); return }
        levels.update(linuxRealtimeLevel(pcm).toDouble(), null)
        if (muted.get()) { chunker.clear(); return }
        chunker.add(pcm) { chunk ->
            val event = LinuxRealtimeWire.append(chunk)
            val direct = synchronized(pendingLock) {
                if (!live) {
                    if (pending.size >= MAX_PENDING_CHUNKS) pending.removeFirst()
                    pending.addLast(event)
                }
                live
            }
            // In order after the pending flush: that ran under the lock this send waited for.
            if (direct) transmit(event)
        }
    }

    /** False when the socket isn't there yet; a socket that refuses an event (closing, or 16 MiB behind) ends the call. */
    private fun transmit(event: String): Boolean {
        val open = socket ?: return false
        val sent = open.send(event)
        if (sent) lastSent.set(nowMs())
        else if (opened.isCompleted) fail(IllegalStateException("The call lost its connection to the voice service."))
        return sent
    }

    /** ElevenLabs closes a socket that hears nothing for a minute; a muted call sends an empty append now and then. */
    private suspend fun keepAlive() {
        while (currentCoroutineContext().isActive && terminal.get() == null) {
            delay(minOf(keepAliveMs, 5_000))
            if (nowMs() - lastSent.get() >= keepAliveMs) transmit(LinuxRealtimeWire.KEEP_ALIVE)
        }
    }

    /** The socket's thread: one server event. */
    private fun received(text: String) {
        if (terminal.get() != null) return
        if (text.length > MAX_EVENT_CHARS) { fail(IllegalStateException("The voice service sent an event that's too large.")); return }
        val event = LinuxRealtimeWire.parse(text)
        when (event?.type) {
            "response.output_audio.delta", "response.audio.delta" -> event.audio?.let { audio(event.responseId, it) }
            "response.created" -> synchronized(silenced) { event.responseId?.let { currentResponse = it } }
            "input_audio_buffer.speech_started" -> flushPlayback()
            "output_audio_buffer.cleared" -> synchronized(silenced) {
                event.responseId?.let(::silence)
                playback.flush()
            }
        }
        // Bound what waits for the reader by size as well as by count: a reader that stops ends the call.
        if (queuedChars.addAndGet(text.length.toLong()) > MAX_QUEUED_CHARS || queuedEvents.incrementAndGet() > MAX_QUEUED_EVENTS) {
            fail(IllegalStateException("The call's event queue is full.")); return
        }
        queue.trySend(text)
    }

    private fun audio(response: String?, base64: String) {
        // A delta that isn't base64 is dropped; the event still reaches the caller.
        val pcm = LinuxRealtimeWire.audio(base64) ?: return
        // Under the same lock as a flush, so a flush can't fall between this check and the add.
        synchronized(silenced) {
            if (response != null && response in silenced) return
            currentResponse = response
            playback.add(pcm)
        }
    }

    /** Runs under the [silenced] lock. */
    private fun silence(response: String) {
        if (response in silenced) return
        silenced.addLast(response)
        if (silenced.size > SILENCED_KEPT) silenced.removeFirst()
    }

    /** The call failed: the reader sees [failure] at once, and the devices are released off this (device) thread. */
    private fun fail(failure: Throwable) {
        if (!terminal.compareAndSet(null, failure)) return
        opened.completeExceptionally(failure)
        levels.close()
        playback.flush()
        // Withdraws an event the reader hasn't taken yet, so the failure is the next thing it sees.
        scope.cancel()
        queue.cancel()
        outgoing.close(failure)
        socket?.cancel()
        releaseLater()
    }

    /** The server ended the call normally: the reader gets what's queued, then the end. */
    private fun end() {
        if (!terminal.compareAndSet(null, IllegalStateException("The voice service ended the call."))) return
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
        /** ElevenLabs closes a socket after 60 s without a client message. */
        const val KEEP_ALIVE_MS = 45_000L
        /** About 2 s of microphone audio in 40 ms chunks. */
        const val MAX_PENDING_CHUNKS = 50
        const val MAX_EVENT_CHARS = 4 * 1024 * 1024
        const val MAX_QUEUED_EVENTS = 4096
        const val MAX_QUEUED_CHARS = 32L * 1024 * 1024
        private const val SILENCED_KEPT = 16
    }
}
