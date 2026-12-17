package dev.hermeskotlin.core.voice

/**
 * Who may speak next on a Realtime socket (Desktop's `ResponseTurns`, realtime-socket-turns.ts). The server runs one
 * response at a time (a second `response.create` is refused with `conversation_already_has_active_response`), the
 * user's own answer goes first, and the rest (Hermes' sentences, notes the voice answers) waits its turn here.
 *
 * Not thread-safe: [RealtimeLiveCall] drives it from its one event loop. Timers go through [schedule], which runs the
 * action on that loop after the delay and returns a cancel.
 */
internal class ResponseTurns(
    /** Sends the events that make the voice say a line as it is. */
    private val say: (String) -> Unit,
    /** Sends `response.create`. */
    private val create: () -> Unit,
    private val schedule: (delayMs: Long, action: () -> Unit) -> () -> Unit,
) {
    enum class Kind { Progress, Close, Nudge }

    private class Deferred(val kind: Kind, val run: () -> Unit)

    private class Line(val text: String, val relayed: Boolean)

    private enum class Slot { Free, Requested, Active }

    private enum class UserTurn { Idle, Awaiting, Answering }

    private var slot = Slot.Free
    private var activeResponseId = ""
    private var ackTimer: (() -> Unit)? = null
    private val speechQueue = ArrayDeque<Line>()
    private var requestingRelayed = false
    private val relayedResponses = LinkedHashSet<String>()
    private val deferred = ArrayDeque<Deferred>()
    private var userSpeaking = false
    private var userTurn = UserTurn.Idle
    private var answerResponseId = ""
    private var settleTimer: (() -> Unit)? = null
    private var responseTranscript = StringBuilder()

    /** Words the response in progress has said so far. */
    fun responseWords(): Int = responseTranscript.split(WHITESPACE).count { it.isNotEmpty() }

    fun assistantTranscript(delta: String) {
        responseTranscript.append(delta)
    }

    /** Whether response [responseId] (else the one in progress) reads out text Hermes handed over. */
    fun relayed(responseId: String?): Boolean = (responseId?.takeIf { it.isNotEmpty() } ?: activeResponseId) in relayedResponses

    fun responseCreated(responseId: String) {
        ackTimer?.invoke()
        ackTimer = null
        if (slot == Slot.Requested && requestingRelayed && responseId.isNotEmpty()) {
            relayedResponses += responseId
            while (relayedResponses.size > RELAYED_KEPT) relayedResponses.remove(relayedResponses.first())
        }
        // Also one the server started by itself (its answer to the user, or to a tool's output): it holds the slot.
        slot = Slot.Active
        activeResponseId = responseId
        responseTranscript = StringBuilder()
        if (userTurn == UserTurn.Awaiting) {
            settleTimer?.invoke()
            settleTimer = null
            userTurn = UserTurn.Answering
            answerResponseId = activeResponseId
        }
    }

    fun responseDone(responseId: String) {
        if (userTurn == UserTurn.Answering && (answerResponseId.isEmpty() || responseId == answerResponseId)) userTurn = UserTurn.Idle
        // Only the response holding the slot frees it: an older one ending late must not let a second one start.
        if (slot != Slot.Active || responseId.isNotEmpty() && activeResponseId.isNotEmpty() && responseId != activeResponseId) {
            pump()
            return
        }
        releaseSlot()
    }

    fun userSpeechStarted() {
        userSpeaking = true
        userTurn = UserTurn.Idle
        settleTimer?.invoke()
        settleTimer = null
        // The server cut its response; the lines queued behind it go too.
        speechQueue.clear()
    }

    fun userSpeechStopped() {
        userSpeaking = false
        // The server's answer to what the user just said comes first; only when none starts in time does our own work run.
        userTurn = UserTurn.Awaiting
        answerResponseId = ""
        settleTimer?.invoke()
        settleTimer = schedule(USER_TURN_SETTLE_MS) {
            settleTimer = null
            if (userTurn == UserTurn.Awaiting) {
                userTurn = UserTurn.Idle
                pump()
            }
        }
    }

    /**
     * The reply's next sentence in the voice, each after the last. [relayed]: the text is Hermes' answer, not a line
     * of the voice's own (the greeting).
     */
    fun speak(text: String, relayed: Boolean = false) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        // Hermes' answer is here: a progress line still waiting would be said after it, as if the task still ran.
        if (relayed) dropDeferred(Kind.Progress)
        if (!canStartTurn() || speechQueue.isNotEmpty()) {
            speechQueue.addLast(Line(trimmed, relayed))
            return
        }
        sayLine(trimmed, relayed)
    }

    /**
     * Asks the model for a turn now, or once the slot is free and the user isn't talking. [note] sends the instruction
     * the turn answers, right before its own response.
     */
    fun requestResponse(kind: Kind = Kind.Progress, note: () -> Unit = {}) {
        val run = {
            note()
            reserveSlot(kind == Kind.Close)
            create()
        }
        if (canStartTurn()) return run()
        // A waiting nudge or close already makes the model speak: a progress line must not add a turn.
        if (kind == Kind.Progress && deferred.any { it.kind != Kind.Progress }) return
        // A second "respond now" while one already waits answers the same words: one reply, not two.
        if (kind == Kind.Nudge && deferred.any { it.kind == Kind.Nudge }) return
        dropDeferred(Kind.Progress)
        deferred.addLast(Deferred(kind, run))
    }

    /** The request was replaced: its sentences, and the close of its long answer, still waiting are never said. */
    fun dropRelayed() {
        speechQueue.removeAll { it.relayed }
        dropDeferred(Kind.Close)
    }

    fun dispose() {
        ackTimer?.invoke()
        settleTimer?.invoke()
        ackTimer = null
        settleTimer = null
        speechQueue.clear()
        deferred.clear()
    }

    private fun dropDeferred(kind: Kind) {
        deferred.removeAll { it.kind == kind }
    }

    private fun reserveSlot(relayed: Boolean) {
        requestingRelayed = relayed
        slot = Slot.Requested
        activeResponseId = ""
        responseTranscript = StringBuilder()
        ackTimer?.invoke()
        // A response asked for that the server never acknowledges (refused) must not hold the slot.
        ackTimer = schedule(RESPONSE_ACK_MS) {
            ackTimer = null
            if (slot == Slot.Requested) releaseSlot()
        }
    }

    private fun releaseSlot() {
        ackTimer?.invoke()
        ackTimer = null
        slot = Slot.Free
        activeResponseId = ""
        pump()
    }

    private fun canStartTurn() = slot == Slot.Free && !userSpeaking && userTurn == UserTurn.Idle

    /** Starts what waited: queued speech first, then the oldest deferred turn. */
    private fun pump() {
        if (!canStartTurn()) return
        val queued = speechQueue.removeFirstOrNull()
        if (queued != null) return sayLine(queued.text, queued.relayed)
        deferred.removeFirstOrNull()?.run?.invoke()
    }

    private fun sayLine(text: String, relayed: Boolean) {
        // Each line runs as one full response (created → done); it holds the slot from now.
        reserveSlot(relayed)
        say(text)
    }

    private companion object {
        const val RELAYED_KEPT = 16
        const val RESPONSE_ACK_MS = 2_500L
        const val USER_TURN_SETTLE_MS = 1_500L
        val WHITESPACE = Regex("""\s+""")
    }
}
