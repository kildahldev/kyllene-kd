package dev.hermeskotlin.core.voice

/**
 * Who may speak next on a Realtime socket (Desktop's `ResponseTurns`, realtime-socket-turns.ts). The server runs one
 * response at a time (a second `response.create` is refused with `conversation_already_has_active_response`), the
 * user's own answer goes first, and the rest (Hermes' sentences, notes the voice answers) waits its turn here.
 *
 * When the person cuts in on Hermes' answer, its sentences not yet heard (the one cut off, from its start, and those
 * behind it) are held, not dropped, until what they said shows what the interruption was ([interruptionOf]): no words,
 * a sound or the voice's own echo, and the answer goes on once it's quiet; "continue", and it goes on as no new
 * request; "stop", a new request handed over or a minute gone, and it's dropped.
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
    /** Sends `response.cancel`, for the response the server started by itself. */
    private val cancel: () -> Unit = {},
) {
    enum class Kind { Progress, Close, Nudge }

    /** How much of a response's audio the person heard before they cut in. */
    enum class Heard { None, Part, Whole }

    private class Deferred(val kind: Kind, val run: () -> Unit)

    /** [turn]: the hand-off whose answer a relayed line is, when known. */
    private class Line(val text: String, val relayed: Boolean, val turn: String? = null)

    /** Hermes' sentences the person cut off, waiting on what their words turn out to be. */
    private class Held {
        var expire: () -> Unit = {}
        val lines = ArrayDeque<Line>()
        /** Their first words after the cut were judged: a request. Only "continue" or "stop" still count. */
        var judged = false
        var transcriptWait: (() -> Unit)? = null
    }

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
    /** The line a `response.create` went out for, until its response starts; the line the one running says. */
    private var requestedLine: Line? = null
    private var activeLine: Line? = null
    /** The relayed line whose response ended last; its audio may still be playing. */
    private var lastLine: Pair<String, Line>? = null
    /** Hermes' lines by the response that says them. */
    private val lineOf = LinkedHashMap<String, Line>()
    private var held: Held? = null
    /** The hand-off whose held answer expired or was stopped: the rest of it, still streaming in, isn't said either. */
    private var droppedTurn: String? = null
    /** A held line said again by a response that started after the cut: done in full, it's said. */
    private var sayingHeld: Line? = null
    /** The voice's last words, for telling its echo from the person. */
    private val voiceSaid = StringBuilder()
    /** The person asked to go on: what the server starts by itself meanwhile is cancelled, and no tool hands it over. */
    private var continuing: (() -> Unit)? = null
    /** Responses the server started by itself while the answer goes on: not played. */
    private val suppressed = LinkedHashSet<String>()

    /** Words the response in progress has said so far. */
    fun responseWords(): Int = responseTranscript.split(WHITESPACE).count { it.isNotEmpty() }

    fun assistantTranscript(delta: String) {
        responseTranscript.append(delta)
        voiceSaid.append(delta)
        if (voiceSaid.length > VOICE_SAID_CHARS) voiceSaid.deleteRange(0, voiceSaid.length - VOICE_SAID_CHARS)
    }

    /** The response running now, or blank. */
    fun activeResponse(): String = activeResponseId

    /**
     * Response [responseId] (else the one running) was cancelled as the server's own while the answer goes on: not
     * played or shown.
     */
    fun suppressing(responseId: String? = null): Boolean = (responseId?.takeIf { it.isNotEmpty() } ?: activeResponseId).let { it.isNotEmpty() && it in suppressed }

    /** The person asked for the rest of the answer just now: a hand-off meanwhile is that, not a new request. */
    fun continuing(): Boolean = continuing != null

    /** Whether some of Hermes' answer waits on what the person's interruption was. */
    fun holding(): Boolean = held != null

    /** Whether response [responseId] (else the one in progress) reads out text Hermes handed over. */
    fun relayed(responseId: String?): Boolean = (responseId?.takeIf { it.isNotEmpty() } ?: activeResponseId) in relayedResponses

    fun responseCreated(responseId: String) {
        ackTimer?.invoke()
        ackTimer = null
        if (slot == Slot.Requested && requestingRelayed && responseId.isNotEmpty()) {
            relayedResponses += responseId
            while (relayedResponses.size > RELAYED_KEPT) relayedResponses.remove(relayedResponses.first())
        }
        val ours = slot == Slot.Requested
        activeLine = if (ours) requestedLine else null
        requestedLine = null
        activeLine?.takeIf { it.relayed && responseId.isNotEmpty() }?.let { line ->
            lineOf[responseId] = line
            while (lineOf.size > RELAYED_KEPT) lineOf.remove(lineOf.keys.first())
        }
        sayingHeld = activeLine?.takeIf { line -> held?.lines?.any { it === line } == true }
        // Also one the server started by itself (its answer to the user, or to a tool's output): it holds the slot.
        slot = Slot.Active
        activeResponseId = responseId
        responseTranscript = StringBuilder()
        // Its reply to "continue", or to the tool call that asked for it: the answer itself is what goes on.
        if (!ours && continuing != null) suppressServers()
        if (userTurn == UserTurn.Awaiting) {
            settleTimer?.invoke()
            settleTimer = null
            userTurn = UserTurn.Answering
            answerResponseId = activeResponseId
        }
    }

    fun responseDone(responseId: String, status: String = "completed") {
        if (userTurn == UserTurn.Answering && (answerResponseId.isEmpty() || responseId == answerResponseId)) userTurn = UserTurn.Idle
        val line = lineOf[responseId]
        if (line != null && status == "completed") lastLine = responseId to line
        // The line asked for just before the cut, said in full after all: it isn't said again.
        if (line != null && line === sayingHeld && status == "completed") held?.lines?.removeAll { it === line }
        if (line === sayingHeld) sayingHeld = null
        // Only the response holding the slot frees it: an older one ending late must not let a second one start.
        if (slot != Slot.Active || responseId.isNotEmpty() && activeResponseId.isNotEmpty() && responseId != activeResponseId) {
            pump()
            return
        }
        releaseSlot()
    }

    /**
     * The person started talking: the server cuts its response. Hermes' line it was saying, unless [heard] says all of
     * it was heard, and those queued behind it are held until what they say shows whether the answer goes on.
     */
    fun userSpeechStarted(heard: (responseId: String) -> Heard? = { null }) {
        userSpeaking = true
        userTurn = UserTurn.Idle
        settleTimer?.invoke()
        settleTimer = null
        endContinuing()
        sayingHeld = null
        held?.transcriptWait?.invoke()
        held?.transcriptWait = null
        // The line that ended last may still be playing; the one running may not have been heard yet at all.
        val ended = lastLine?.takeIf { (id, _) -> heard(id).let { it == Heard.None || it == Heard.Part } }?.second
        val running = when (slot) {
            Slot.Requested -> requestedLine
            Slot.Active -> activeLine?.takeIf { heard(activeResponseId) != Heard.Whole }
            Slot.Free -> null
        }?.takeIf { it.relayed }
        lastLine = null
        val cut = listOfNotNull(ended, running).distinct()
        val queued = speechQueue.filter { it.relayed }
        // The voice's own lines (the greeting) aren't held: the person cut in on them.
        speechQueue.clear()
        if (held == null && cut.isEmpty() && queued.isEmpty()) return
        val keep = held ?: Held().also { fresh ->
            held = fresh
            fresh.expire = schedule(HELD_MS) {
                if (held === fresh) dropHeld(forGood = true)
            }
        }
        keep.lines.removeAll { line -> cut.any { it === line } }
        for (line in cut.reversed()) keep.lines.addFirst(line)
        keep.lines.addAll(queued)
        // Something more was cut off: what they say now is judged afresh.
        if (cut.isNotEmpty() || queued.isNotEmpty()) keep.judged = false
    }

    /**
     * What the person said, whole ([transcript]), after they started talking. While Hermes' answer is held, it's
     * judged: whether the answer goes on, is dropped, or waits.
     */
    fun userSaid(transcript: String): Interruption? {
        val keep = held ?: return null
        keep.transcriptWait?.invoke()
        keep.transcriptWait = null
        // The server answers what was said on its own, right after its words come in: that reply starts first, so
        // it isn't taken for the held line's.
        if (slot == Slot.Free && userTurn == UserTurn.Idle && !userSpeaking) awaitUserAnswer()
        val what = interruptionOf(transcript, voiceSaid.toString())
        when (what) {
            // A sound or a nod: on it goes once it's quiet, after any reply the server makes to it. A hand-off in that
            // reply still drops it, in case the person meant something by it.
            Interruption.Nothing -> if (!keep.judged) resume(continuing = false)
            // The voice's own words heard back: the server's reply to them would answer itself, so it's cancelled
            // and its hand-off not run, as for "continue".
            Interruption.Echo -> if (!keep.judged) resume(continuing = true)
            // On it goes, as the answer to that: the server's own reply to it is cancelled, its hand-off not run.
            Interruption.Resume -> resume(continuing = true)
            Interruption.Stop -> {
                dropHeld(forGood = true)
                dropDeferred(Kind.Close)
            }
            // What they asked is answered first; a hand-off drops the rest, "continue" brings it back.
            Interruption.Request -> keep.judged = true
        }
        return what
    }

    fun userSpeechStopped() {
        userSpeaking = false
        // No words come in for it: a sound, not the person. The answer goes on.
        held?.takeIf { !it.judged }?.let { keep ->
            keep.transcriptWait?.invoke()
            keep.transcriptWait = schedule(TRANSCRIPT_WAIT_MS) {
                keep.transcriptWait = null
                if (held === keep && !keep.judged) resume(continuing = false)
            }
        }
        awaitUserAnswer()
    }

    /** The server's answer to what the user just said comes first; only when none starts in time does our own work run. */
    private fun awaitUserAnswer() {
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
    fun speak(text: String, relayed: Boolean = false, turn: String? = null) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val line = Line(trimmed, relayed, turn?.takeIf { relayed && it.isNotEmpty() })
        if (relayed) {
            // The rest of an answer that expired unsaid: said alone, it would start mid-way.
            if (line.turn != null && line.turn == droppedTurn) return
            // Hermes' answer is here: a progress line still waiting would be said after it, as if the task still ran.
            dropDeferred(Kind.Progress)
            held?.let { keep ->
                val heldTurn = keep.lines.firstNotNullOfOrNull { it.turn }
                // The rest of an answer the person cut in on waits with it; a newer request's answer replaces it.
                if (line.turn == null || heldTurn == null || line.turn == heldTurn) {
                    keep.lines.addLast(line)
                    return
                }
                dropHeld()
            }
        }
        if (!canStartTurn() || speechQueue.isNotEmpty()) {
            speechQueue.addLast(line)
            return
        }
        sayLine(line)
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
        droppedTurn = null
        dropDeferred(Kind.Close)
        dropHeld()
        endContinuing()
    }

    /** The request was steered: what was held of its answer from before isn't said; what it says from now is. */
    fun steered() {
        droppedTurn = null
        dropHeld()
    }

    /**
     * The held rest of the answer is never said. [forGood]: neither is what streams in of it later, which said alone
     * would start mid-way.
     */
    private fun dropHeld(forGood: Boolean = false) {
        val keep = held ?: return
        held = null
        if (forGood) droppedTurn = keep.lines.firstNotNullOfOrNull { it.turn }
        keep.expire()
        keep.transcriptWait?.invoke()
    }

    fun dispose() {
        ackTimer?.invoke()
        settleTimer?.invoke()
        ackTimer = null
        settleTimer = null
        dropHeld()
        endContinuing()
        speechQueue.clear()
        deferred.clear()
    }

    /**
     * The held lines go first, the cut one from its start, once nothing else holds the turn. [continuing]: the person
     * asked for them, so what the server says or hands over for that meanwhile is not.
     */
    private fun resume(continuing: Boolean) {
        val keep = held ?: return
        dropHeld()
        for (line in keep.lines.reversed()) speechQueue.addFirst(line)
        endContinuing()
        if (continuing) {
            this.continuing = schedule(CONTINUE_WINDOW_MS) { this.continuing = null }
            // The server's reply to it already started (its words came in late): cut too.
            if (slot == Slot.Active && activeLine == null) suppressServers()
        }
        pump()
    }

    /** Cancels the response the server started by itself; what comes of it isn't played or shown. */
    private fun suppressServers() {
        if (activeResponseId.isEmpty() || activeResponseId in suppressed) return
        suppressed += activeResponseId
        while (suppressed.size > RELAYED_KEPT) suppressed.remove(suppressed.first())
        cancel()
    }

    private fun endContinuing() {
        continuing?.invoke()
        continuing = null
    }

    private fun dropDeferred(kind: Kind) {
        deferred.removeAll { it.kind == kind }
    }

    private fun reserveSlot(relayed: Boolean) {
        requestingRelayed = relayed
        requestedLine = null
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
        requestedLine = null
        activeLine = null
        pump()
    }

    private fun canStartTurn() = slot == Slot.Free && !userSpeaking && userTurn == UserTurn.Idle

    /** Starts what waited: queued speech first, then the oldest deferred turn. */
    private fun pump() {
        if (!canStartTurn()) return
        val queued = speechQueue.removeFirstOrNull()
        if (queued != null) return sayLine(queued)
        deferred.removeFirstOrNull()?.run?.invoke()
    }

    private fun sayLine(line: Line) {
        // Each line runs as one full response (created → done); it holds the slot from now.
        reserveSlot(line.relayed)
        requestedLine = line
        say(line.text)
    }

    private companion object {
        const val RELAYED_KEPT = 16
        const val RESPONSE_ACK_MS = 2_500L
        const val USER_TURN_SETTLE_MS = 1_500L
        /** How long the rest of an answer the person cut in on is kept for "continue". */
        const val HELD_MS = 60_000L
        /** How long after the person stops their words may take to come in; none by then, and it was a sound. */
        const val TRANSCRIPT_WAIT_MS = 2_500L
        /**
         * How long after "continue" the server's own replies are cancelled and a hand-off is taken as that: its reply
         * to a tool's output came 3.5 to 5.8 s after it.
         */
        const val CONTINUE_WINDOW_MS = 10_000L
        const val VOICE_SAID_CHARS = 1_000
        val WHITESPACE = Regex("""\s+""")
    }
}