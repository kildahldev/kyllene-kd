package dev.hermeskotlin.core.voice

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.errorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** A sample of [voice] being played ([playing] once its audio comes), or one that couldn't be ([failed]). */
data class VoicePreview(val voice: String, val playing: Boolean = false, val failed: Boolean = false)

/**
 * Plays a short sample of an ElevenLabs live voice, as a call would sound in it. The gateway has no other way to voice
 * one: its voices route lists no sample and its text-to-speech takes no voice. So this opens a live session as a call
 * does (`POST /api/audio/voice-live/session`, no history), on the call's own audio ([LiveCalls.createRealtime]),
 * switches the session's voice to the one asked for, has it say [SAMPLE] and hangs up.
 *
 * Nothing the user says goes anywhere: the microphone is muted before it opens and its frames are dropped, no tool
 * call is answered or handed to Hermes, and nothing is kept. It ends once the sample has played, after [capMs] at
 * most (each second connected is paid), when [stop] is called, or when another sample starts; one at a time, and
 * none while a call is on ([busy]). Starting one is up to the user: it costs them connected time.
 */
class LiveVoicePreviewer(
    private val audio: AudioApi,
    private val calls: LiveCalls,
    private val scope: CoroutineScope,
    /** A live call is on: no sample then. */
    private val busy: () -> Boolean = { false },
    private val capMs: Long = PREVIEW_CAP_MS,
    /** Where the sample runs: releasing the call's devices can block. */
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Told of each sample as it starts, so a call starting elsewhere can end it and wait for its devices. */
    private val track: (Job) -> Unit = {},
) {
    private val _state = MutableStateFlow<VoicePreview?>(null)
    val state: StateFlow<VoicePreview?> = _state.asStateFlow()

    @Volatile private var job: Job? = null

    /** Plays a sample of [voice] (a name ElevenLabs knows, or a library voice's ID), ending any sample playing. */
    fun play(gateway: GatewayUrl, profile: String?, voice: String) {
        stop()
        if (busy() || voice.isBlank()) return
        val device = calls.createRealtime() ?: run {
            _state.value = VoicePreview(voice, failed = true)
            return
        }
        _state.value = VoicePreview(voice)
        val started = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            val mine = coroutineContext[Job]
            val heard = try {
                withTimeout(capMs) { sample(device, gateway, profile, voice) }
            } catch (_: TimeoutCancellationException) {
                // The cap: a sample that played went on too long, one that didn't never came.
                _state.value?.playing == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            } finally {
                withContext(NonCancellable) { device.close() }
            }
            if (job === mine) {
                job = null
                _state.update { if (it?.voice == voice) (if (heard) null else VoicePreview(voice, failed = true)) else it }
            }
        }
        job = started
        track(started)
        started.start()
    }

    /** Ends the sample playing, if any, at once; a failed one's mark goes too. */
    fun stop() {
        val running = job
        job = null
        running?.cancel()
        _state.value = null
    }

    /** One sample, start to end; true once it was heard to its end. */
    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun sample(device: RealtimeCall, gateway: GatewayUrl, profile: String?, voice: String): Boolean {
        val grant = when (val result = audio.startRealtimeLive(gateway, LiveEngines.ELEVENLABS_LIVE, emptyList(), profile)) {
            is ApiResult.Success -> result.value
            else -> error(result.errorMessage ?: "No session")
        }
        // Muted before the microphone opens, and what it hears anyway is dropped here: nothing said is sent.
        device.setMuted(true)
        device.connect(grant.url, grant.protocols) { }
        check(device.send(previewSessionUpdate(grant.sessionUpdate, voice).toString())) { "The socket closed." }
        var configured = false
        var queuedMs = 0L
        for (raw in device.events) {
            when (val event = parseRealtimeEvent(raw)) {
                RealtimeEvent.Configured -> if (!configured) {
                    configured = true
                    RealtimeCommands.say(SAMPLE).forEach(device::send)
                }
                is RealtimeEvent.Audio -> {
                    val pcm = runCatching { Base64.decode(event.base64) }.getOrNull()
                    if (pcm != null && pcm.isNotEmpty()) {
                        queuedMs += pcm.size / BYTES_PER_MS
                        device.play(pcm)
                        _state.update { if (it?.voice == voice && !it.playing) it.copy(playing = true) else it }
                    }
                }
                is RealtimeEvent.ResponseDone -> if (configured) {
                    // The sample is all here: what is still queued plays out, then the call ends.
                    if (queuedMs > 0) playOut(device, queuedMs)
                    return queuedMs > 0 && event.status.let { it.isEmpty() || it == "completed" }
                }
                is RealtimeEvent.Failure -> if (event.code != "conversation_already_has_active_response") error(event.message)
                // Tool calls, transcripts and the rest: a sample answers none of them.
                else -> Unit
            }
        }
        // The server hung up first.
        return false
    }

    /** Waits for the speaker to play what was queued, giving up when it stops moving. */
    private suspend fun playOut(device: RealtimeCall, queuedMs: Long) {
        var last = device.playedMs()
        var stillMs = 0L
        while (device.playedMs() < queuedMs - PLAYED_SLACK_MS) {
            delay(POLL_MS)
            val played = device.playedMs()
            if (played == last) {
                stillMs += POLL_MS
                if (stillMs >= STALLED_MS) return
            } else {
                stillMs = 0
                last = played
            }
        }
        // What the speaker was handed last is still in its buffer.
        delay(TAIL_MS)
    }

    companion object {
        /** What every sample says. */
        const val SAMPLE = "Hi, this is how I sound on a call."

        /** The longest a sample stays connected, from the tap. */
        const val PREVIEW_CAP_MS = 15_000L

        private const val BYTES_PER_MS = 48
        private const val POLL_MS = 100L
        private const val STALLED_MS = 1_500L
        private const val PLAYED_SLACK_MS = 40L
        private const val TAIL_MS = 250L
    }
}

/** The gateway's `session.update` with [voice] as the voice the session speaks in (`session.audio.output.voice`). */
fun previewSessionUpdate(update: JsonObject, voice: String): JsonObject {
    val session = update["session"] as? JsonObject ?: JsonObject(emptyMap())
    val audio = session["audio"] as? JsonObject ?: JsonObject(emptyMap())
    val output = audio["output"] as? JsonObject ?: JsonObject(emptyMap())
    val withVoice = JsonObject(output + ("voice" to JsonPrimitive(voice)))
    return JsonObject(update + ("session" to JsonObject(session + ("audio" to JsonObject(audio + ("output" to withVoice))))))
}
