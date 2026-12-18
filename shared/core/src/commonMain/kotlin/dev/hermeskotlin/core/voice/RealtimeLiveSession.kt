package dev.hermeskotlin.core.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.TimeSource

/**
 * The device's side of a WebSocket live call (ElevenLabs Realtime): the socket, the microphone and the speaker, and
 * nothing of the protocol, which [RealtimeLiveSession] speaks over it. Audio is 24 kHz mono 16-bit little-endian PCM
 * both ways. One call per instance.
 */
interface RealtimeCall {
    /**
     * Opens the socket to [url], offering [protocols] as its subprotocols (one of them carries the token: never log
     * them), then the microphone and the speaker. Returns once the socket is open; throws when it can't be. Each
     * microphone frame goes to [onMicFrame], from any thread, while not muted.
     */
    suspend fun connect(url: String, protocols: List<String>, onMicFrame: (ByteArray) -> Unit)

    /** The socket's text frames. Closes when the socket does. */
    val events: ReceiveChannel<String>

    /** The close code the socket ended with, once [events] has closed; null when it never said (dropped). */
    fun closeCode(): Int?

    /** Sends a text frame; false when the socket isn't open. */
    fun send(event: String): Boolean

    /** Queues voice audio after what is already queued. */
    fun play(pcm: ByteArray)

    /** Drops every bit of voice audio not yet heard, at once (the person cut in). */
    fun flushPlayback()

    /** Milliseconds of voice audio the speaker has played since the call began; what was flushed unheard doesn't count. */
    fun playedMs(): Long

    /** The voice is making sound right now; polled. */
    fun speaking(): Boolean

    /** The microphone level, 0..1; polled. */
    fun micLevel(): Float

    fun setMuted(muted: Boolean)

    val audioOutput: LiveAudioOutput? get() = null

    /** Hangs up and frees the socket, microphone and speaker. Safe to call more than once. */
    fun close()
}

/**
 * An ElevenLabs Realtime call as [LiveConversation][LiveCall] sees a GPT-Live one: the vendor's events come out of
 * [events] in GPT-Live's shape (transcripts, `session.delegation.created`, `session.closed`), and GPT-Live's commands
 * sent in are carried out on this wire. Hermes' reply ([LiveCommands.commentary]) is said word for word, one sentence
 * after the last; [LiveCommands.thinking] and [LiveCommands.instructions] become quiet notes for the model, and
 * [LiveCommands.nudge] a note it answers. Desktop's RealtimeSocketLiveSession.
 *
 * Each hand-off tool call the model makes comes out as a delegation with its action and request
 * ([LiveEvent.Delegation]); the tool is answered at once and Hermes works in the background.
 *
 * Everything that touches the protocol's state runs on one loop in [parent], in order.
 */
class RealtimeLiveSession(
    private val call: RealtimeCall,
    parent: CoroutineScope,
    private val sessionLimitMs: Long = ELEVENLABS_SESSION_LIMIT_MS,
) : LiveCall {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val inbox = Channel<() -> Unit>(Channel.UNLIMITED)
    private val outgoing = Channel<String>(Channel.UNLIMITED)
    override val events: ReceiveChannel<String> = outgoing
    override val audioOutput: LiveAudioOutput? get() = call.audioOutput

    private val started = TimeSource.Monotonic.markNow()
    private fun now(): Long = started.elapsedNow().inWholeMilliseconds

    private val turns = ResponseTurns(
        say = { text -> RealtimeCommands.say(text).forEach(::sendWire) },
        create = { sendWire(RealtimeCommands.responseCreate()) },
        schedule = ::schedule,
        cancel = { sendWire(RealtimeCommands.responseCancel()) },
    )
    private val toolCalls = CompletedToolCalls(::onToolCall)
    private var greeting = ""
    private var configured = false
    @Volatile private var finished = false
    @Volatile private var muted = false
    @Volatile private var lastSentAt = 0L
    private val pendingFrames = ArrayDeque<String>()
    private var activeDelegationId: String? = null
    private var userSpeechAt = 0L
    private val captions = ExpressionTagFilter()

    /** Audio queued on the speaker so far, by item: where in the call's playback each starts, and how long it is. */
    private class Spoken(val itemId: String, val contentIndex: Int, val responseId: String, val startMs: Long, var durationMs: Long)

    private val spoken = ArrayList<Spoken>()
    private var queuedMs = 0L
    /** Items the person cut off: the rest of their audio, still streaming in, isn't played. */
    private val cut = LinkedHashSet<String>()

    /** Not how this call connects: see [open]. */
    override suspend fun connect(answer: suspend (offerSdp: String) -> String) {
        throw UnsupportedOperationException("An ElevenLabs call opens with a grant, not an SDP offer.")
    }

    /**
     * Connects with [grant], sends its `session.update`, and once the session is in force, has the voice say the
     * grant's greeting when [greet]. Returns once the socket is open; throws when it can't be.
     */
    suspend fun open(grant: RealtimeGrant, greet: Boolean = true) {
        greeting = if (greet) grant.greeting else ""
        scope.launch {
            for (action in inbox) {
                // One event that can't be handled mustn't end the call.
                try {
                    action()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
        call.connect(grant.url, grant.protocols, ::onMicFrame)
        sendWire(grant.sessionUpdate.toString())
        inbox.trySend { flushPendingFrames() }
        scope.launch {
            for (raw in call.events) inbox.trySend { handle(raw) }
            inbox.trySend { finish(realtimeCloseReason(call.closeCode() ?: 1006, now(), sessionLimitMs)) }
        }
        scope.launch {
            // A muted or quiet call sends nothing; the server closes a socket idle for a minute (Desktop's keep-alive).
            while (isActive) {
                delay(KEEP_ALIVE_CHECK_MS)
                inbox.trySend { if (now() - lastSentAt >= KEEP_ALIVE_MS) sendWire(RealtimeCommands.append("")) }
            }
        }
    }

    override fun send(event: String): Boolean {
        if (finished) return false
        val parsed = runCatching { Json.parseToJsonElement(event).jsonObject }.getOrNull() ?: return false
        inbox.trySend { carryOut(parsed) }
        return true
    }

    override fun speaking() = !finished && call.speaking()

    override fun micLevel() = if (finished || muted) 0f else call.micLevel()

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        call.setMuted(muted)
    }

    override fun close() {
        if (finished) return
        finished = true
        scope.cancel()
        turns.dispose()
        outgoing.close()
        inbox.close()
        call.close()
    }

    // GPT-Live's commands, on this wire.

    private fun carryOut(command: JsonObject) {
        val content = (command["content"] as? JsonPrimitive)?.contentOrNull.orEmpty().replace(WHITESPACE, " ").trim()
        when ((command["type"] as? JsonPrimitive)?.contentOrNull) {
            "session.commentary.append" -> turns.speak(content, relayed = true, turn = (command["delegation_id"] as? JsonPrimitive)?.contentOrNull)
            "session.thinking.append" -> if (content.isNotEmpty()) note("[Task status] $content")
            "session.instructions.append" -> if (content.isNotEmpty()) note("[System] $content")
            LiveCommands.NUDGE -> if (content.isNotEmpty()) turns.requestResponse(ResponseTurns.Kind.Nudge) { note("[System] $content") }
            LiveCommands.DROP_RELAYED -> turns.dropRelayed()
            "session.close" -> close()
        }
    }

    private fun note(text: String) {
        sendWire(RealtimeCommands.note(text))
    }

    // The server's events.

    private fun handle(raw: String) {
        when (val event = parseRealtimeEvent(raw)) {
            RealtimeEvent.Configured -> if (!configured) {
                configured = true
                emit(buildJsonObject { put("type", "session.started") })
                if (greeting.isNotEmpty()) turns.speak(greeting)
            }
            is RealtimeEvent.Audio -> onAudio(event)
            is RealtimeEvent.AssistantTranscript -> if (!turns.suppressing(event.responseId)) {
                turns.assistantTranscript(event.delta)
                val shown = captions.take(event.itemId.orEmpty(), event.delta)
                if (shown.isNotEmpty()) transcript("session.output_transcript.delta", shown, now(), now())
            }
            is RealtimeEvent.UserTranscript -> {
                val text = event.text.trim()
                turns.userSaid(text)
                if (text.isNotEmpty()) transcript("session.input_transcript.delta", "$text ", userSpeechAt.takeIf { it > 0 } ?: now(), now())
            }
            RealtimeEvent.SpeechStarted -> onSpeechStarted()
            RealtimeEvent.SpeechStopped -> turns.userSpeechStopped()
            is RealtimeEvent.ResponseCreated -> turns.responseCreated(event.responseId)
            is RealtimeEvent.ResponseDone -> {
                // Tool calls first: a hand-off's follow-up turn then queues behind this response's release.
                toolCalls.responseDone(event.responseId, event.status, event.calls)
                turns.responseDone(event.responseId, event.status)
            }
            is RealtimeEvent.ArgumentsDone -> toolCalls.argumentsDone(event.call, event.responseId)
            is RealtimeEvent.ItemDone -> toolCalls.itemDone(event.call)
            is RealtimeEvent.Failure -> when (event.code) {
                // A response asked for while the server runs its own: refused, not a failure to show. The slot frees itself.
                "conversation_already_has_active_response" -> Unit
                // Cancelling the server's own reply to "continue" after it ended: nothing to show either.
                "response_cancel_not_active" -> Unit
                else -> emit(buildJsonObject {
                    put("type", "error")
                    putJsonObject("error") { put("message", event.message) }
                })
            }
            null -> Unit
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun onAudio(event: RealtimeEvent.Audio) {
        // The cut reply's rest, or the server's own reply while the answer goes on: not played.
        if (event.itemId in cut || turns.suppressing()) return
        val pcm = runCatching { Base64.decode(event.base64) }.getOrNull() ?: return
        if (pcm.isEmpty()) return
        val ms = (pcm.size / BYTES_PER_MS).toLong()
        // The speaker may have run dry since: the next audio starts where playback is now, not where the queue ended.
        queuedMs = maxOf(queuedMs, call.playedMs())
        val last = spoken.lastOrNull()
        if (last != null && last.itemId == event.itemId && last.startMs + last.durationMs == queuedMs) {
            last.durationMs += ms
        } else {
            spoken += Spoken(event.itemId, event.contentIndex, turns.activeResponse(), queuedMs, ms)
            if (spoken.size > SPOKEN_KEPT) spoken.removeAt(0)
        }
        queuedMs += ms
        call.play(pcm)
    }

    private fun onSpeechStarted() {
        userSpeechAt = now()
        val played = call.playedMs()
        // Hermes' sentence the person cut off, and those after it, wait on what they say (ResponseTurns).
        turns.userSpeechStarted { responseId -> heard(responseId, played) }
        // The server cuts its reply: the model keeps in its context only what the person heard of it.
        for (item in spoken) {
            if (item.itemId.isEmpty() || played >= item.startMs + item.durationMs) continue
            cut += item.itemId
            sendWire(RealtimeCommands.truncate(item.itemId, item.contentIndex, (played - item.startMs).coerceAtLeast(0)))
        }
        while (cut.size > SPOKEN_KEPT) cut.remove(cut.first())
        spoken.clear()
        call.flushPlayback()
        queuedMs = call.playedMs()
    }

    /** How much of response [responseId]'s audio had been played by [played]; null when none of it was queued. */
    private fun heard(responseId: String, played: Long): ResponseTurns.Heard? {
        val parts = spoken.filter { it.responseId == responseId && responseId.isNotEmpty() }.takeIf { it.isNotEmpty() } ?: return null
        return when {
            played <= parts.first().startMs -> ResponseTurns.Heard.None
            played >= parts.last().startMs + parts.last().durationMs -> ResponseTurns.Heard.Whole
            else -> ResponseTurns.Heard.Part
        }
    }

    private fun onToolCall(function: RealtimeFunctionCall) {
        val tool = HAND_OFF_TOOLS[function.name.orEmpty()]
        if (tool == null) {
            sendWire(RealtimeCommands.toolOutput(function.callId, buildJsonObject { put("error", "Unknown tool: ${function.name}") }))
            return
        }
        // The person said "continue": the answer goes on as it was, not as a new request for Hermes.
        if (tool.action != HandOff.Cancel && turns.continuing()) {
            sendWire(RealtimeCommands.toolOutput(function.callId, buildJsonObject {
                put("status", "continuing")
                put("note", CONTINUING_NOTE)
            }))
            return
        }
        val request = tool.argument?.let { (parseToolArguments(function.arguments)[it] as? JsonPrimitive)?.contentOrNull?.trim() }
            ?.takeIf { it.isNotEmpty() }
        val delegationId = if (tool.action == HandOff.Ask) function.callId else activeDelegationId ?: function.callId
        // The server answers the tool's output with a turn of its own (observed on ElevenLabs), in which the voice
        // restates the task: no response is asked for here, which the server would refuse.
        sendWire(RealtimeCommands.toolOutput(function.callId, buildJsonObject { put("status", tool.status) }))
        when (tool.action) {
            HandOff.Ask -> {
                // A new request: what is still waiting to be said of the last one's answer isn't.
                turns.dropRelayed()
                activeDelegationId = function.callId
            }
            HandOff.Cancel -> {
                turns.dropRelayed()
                activeDelegationId = null
            }
            // The answer changes: what was held of it from before isn't said.
            HandOff.Steer -> turns.steered()
        }
        emit(buildJsonObject {
            put("type", "session.delegation.created")
            putJsonObject("delegation") {
                put("id", delegationId)
                put("action", tool.action.name.lowercase())
                request?.let { put("request", it) }
            }
        })
    }

    // Plumbing.

    @OptIn(ExperimentalEncodingApi::class)
    private fun onMicFrame(pcm: ByteArray) {
        if (muted || finished) return
        val frame = RealtimeCommands.append(Base64.encode(pcm))
        // Sent straight from the microphone's thread; only the frames before the socket opens wait on the loop.
        if (!configuredSocket || !call.send(frame)) inbox.trySend { holdFrame(frame) } else lastSentAt = now()
    }

    /** The `session.update` went out: frames go straight to the socket from here. */
    @Volatile private var configuredSocket = false

    private fun holdFrame(frame: String) {
        if (configuredSocket) {
            if (call.send(frame)) lastSentAt = now()
        } else if (pendingFrames.size < PENDING_FRAME_LIMIT) {
            pendingFrames.addLast(frame)
        }
    }

    private fun flushPendingFrames() {
        configuredSocket = true
        while (pendingFrames.isNotEmpty()) sendWire(pendingFrames.removeFirst())
    }

    private fun sendWire(event: String) {
        if (!finished && call.send(event)) lastSentAt = now()
    }

    private fun transcript(type: String, text: String, startMs: Long, endMs: Long) = emit(buildJsonObject {
        put("type", type)
        put("delta", text)
        put("start_ms", startMs)
        put("end_ms", endMs)
    })

    private fun emit(event: JsonObject) {
        outgoing.trySend(event.toString())
    }

    private fun finish(reason: String) {
        if (finished) return
        emit(buildJsonObject {
            put("type", "session.closed")
            put("reason", reason)
        })
        finished = true
        turns.dispose()
        outgoing.close()
        inbox.close()
        call.close()
        scope.cancel()
    }

    private fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
        val job = scope.launch {
            delay(delayMs)
            inbox.trySend(action)
        }
        return { job.cancel() }
    }

    private companion object {
        /** 24 kHz, 16-bit mono. */
        const val BYTES_PER_MS = 48
        const val PENDING_FRAME_LIMIT = 50
        const val SPOKEN_KEPT = 8
        const val KEEP_ALIVE_MS = 45_000L
        const val KEEP_ALIVE_CHECK_MS = 5_000L
        const val CONTINUING_NOTE = "Not handed to Hermes: the user asked to continue, and the rest of Hermes' answer is being said now. Say nothing about it."
        val WHITESPACE = Regex("""\s+""")
    }
}

/**
 * Drops the voice's expression tags (`[cheerful]`) from its transcript as it streams: a tag can arrive split over two
 * deltas, so an opened one is held back until it closes or turns out not to be one.
 */
internal class ExpressionTagFilter {
    private var item = ""
    private var held = ""

    /** The part of [delta] (of item [itemId]) to show. */
    fun take(itemId: String, delta: String): String {
        if (itemId != item) {
            item = itemId
            held = ""
        }
        val text = held + delta
        val open = text.lastIndexOf('[')
        val holdFrom = if (open >= 0 && text.indexOf(']', open) < 0 && text.length - open <= MAX_TAG) open else text.length
        held = text.substring(holdFrom)
        return withoutExpressionTags(text.substring(0, holdFrom))
    }

    private companion object {
        const val MAX_TAG = 24
    }
}