package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.InputAnswers
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.SendOutcome
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.core.chat.VoiceLiveTurn
import dev.hermeskotlin.core.voice.LiveCall
import dev.hermeskotlin.core.voice.DelegationPrompt
import dev.hermeskotlin.core.voice.HandOff
import dev.hermeskotlin.core.voice.LiveCommands
import dev.hermeskotlin.core.voice.LiveEvent
import dev.hermeskotlin.core.voice.LiveFragment
import dev.hermeskotlin.core.voice.LiveHistoryMessage
import dev.hermeskotlin.core.voice.VoiceAnswers
import dev.hermeskotlin.core.voice.DeviceLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import dev.hermeskotlin.core.voice.commentaryChunks
import dev.hermeskotlin.core.voice.delegationPrompt
import dev.hermeskotlin.core.voice.isVoiceStopCommand
import dev.hermeskotlin.core.voice.liveHistory
import dev.hermeskotlin.core.voice.parseLiveEvent
import dev.hermeskotlin.core.voice.speakableCut
import dev.hermeskotlin.core.voice.speakableText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.TimeSource
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.getString

/**
 * One GPT-Live call in a chat, Desktop's useVoiceLiveConversation: the voice model owns the microphone and
 * the speaker; each request it hands over becomes a Hermes turn in [session], and the reply streams back to
 * it a sentence at a time while Hermes writes it, with the running tool as quiet progress.
 *
 * A newer request stops a turn still running, so what the voice says answers what was asked last.
 */
internal class LiveConversation(
    private val call: LiveCall,
    private val session: ChatSession,
    private val state: MutableStateFlow<VoiceChatState>,
    /** An approval is only taken while the phone is unlocked. */
    private val lock: DeviceLock = DeviceLock.None,
    /** A call the agent placed: what the voice is told to say first, why it called. */
    private val opener: String? = null,
    /** The session has answered or failed; finishing transport setup alone is not a result. */
    private val onConnectionResult: suspend () -> Unit = {},
    /**
     * The voice hands work over with the `ask_hermes` / `steer_hermes` / `cancel_hermes` tools (ElevenLabs, through
     * [dev.hermeskotlin.core.voice.RealtimeLiveSession]), not GPT-Live's delegation. It says Hermes' reply word for
     * word, so what Herald itself has it say goes as an instruction it answers in its own words.
     */
    private val handOff: Boolean = false,
    /** Milliseconds on a monotonic clock: how long a task has run, and the status notes' spacing. */
    private val clock: () -> Long = monotonicClock(),
    /**
     * Read once the voice is up: the greeting left out of the call's opening because a turn was running as it
     * connected (see [VoiceController]); null when none was. The voice then greets with it itself, adding, when the
     * call joins that turn, that Hermes is still at work.
     */
    private val heldGreeting: () -> String? = { null },
    /** The time now in epoch milliseconds, against which a running turn's start ([ChatState.turnStartedAtMillis]) is read. */
    private val wallClock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val transcript = ArrayList<LiveFragment>()
    private var eventSeq = 0
    private var delegation: Job? = null
    private var delegationId: String? = null
    /** The question or approval the voice was given to ask; the next request it hands over answers it. */
    private var asking: InputRequest? = null
    /**
     * What was said, by both, since [asking] began: the answer is the person's last words in it. Their transcript
     * lags the voice's, so it's put in order by time, not by when it came; a piece without times goes after the one
     * before it.
     */
    private val heard = ArrayList<Pair<LiveFragment, Long>>()
    /** Each piece the person says, counted: their answer is taken once they stop. */
    private var userPieces = 0
    /** The request an answer is going out for: another handover meanwhile isn't a second answer. */
    private var answering: String? = null
    /** Taking what the person said as the answer, the voice not having handed it over (yet). */
    private var taking: Job? = null
    /**
     * Held while what was said is judged as the answer, until the answer is sent: one judging at a time, so the
     * voice handing over what was just taken waits for it to be in, not for Hermes's whole turn after it.
     */
    private val judging = Mutex()
    /**
     * Where the person's last answer ended in the call (0 when its pieces had no times), while they haven't said
     * anything new since: a handover then is that answer again, not a new request.
     */
    private var answeredUpTo: Long? = null
    private val announced = mutableSetOf<String>()
    /** Approvals the voice said wait for the phone to be unlocked. */
    private val heldBack = mutableSetOf<String>()
    /** The voice was told how to ask for Hermes. */
    private var steered = false

    /** The chat so far, for the voice to open with. */
    fun history(): List<LiveHistoryMessage> = liveHistory(
        session.state.value.messages.mapNotNull { message ->
            when (message) {
                is ChatMessage.User -> LiveFragment.Speaker.User to message.text
                is ChatMessage.Assistant -> LiveFragment.Speaker.Assistant to speakableText(message.text)
                else -> null
            }
        },
    )

    /**
     * Runs the call until it ends: hung up, "stop" said, or dropped. [connect] opens it (it throws when it
     * can't). Returns what went wrong, or null for an ending the person chose.
     */
    suspend fun run(connect: suspend () -> Unit): String? = coroutineScope {
        val ended = CompletableDeferred<String?>()
        val started = CompletableDeferred<Unit>()
        try {
            connect()
        } catch (e: CancellationException) {
            call.close()
            throw e
        } catch (e: Exception) {
            call.close()
            return@coroutineScope e.message ?: getString(Res.string.voice_error_live_start)
        }
        state.update { it.copy(phase = VoicePhase.Listening) }
        val poll = launch {
            while (isActive) {
                val speaking = call.speaking()
                if (speaking) onConnectionResult()
                state.update {
                    it.copy(
                        phase = when {
                            speaking -> VoicePhase.Speaking
                            // Or the turn after an answer taken from what was said.
                            delegationId != null || delegation?.isActive == true -> VoicePhase.Thinking
                            else -> VoicePhase.Listening
                        },
                        level = if (it.muted || speaking) 0f else call.micLevel(),
                    )
                }
                delay(POLL_MS)
            }
        }
        val reader = launch {
            var utterance = StringBuilder()
            var settle: Job? = null
            for (raw in call.events) {
                when (val event = parseLiveEvent(raw)) {
                    is LiveEvent.Transcript -> {
                        if (event.fragment.speaker == LiveFragment.Speaker.Assistant) onConnectionResult()
                        transcript += event.fragment
                        if (transcript.size > MAX_FRAGMENTS) transcript.subList(0, transcript.size - KEPT_FRAGMENTS).clear()
                        caption(event.fragment)
                        val fragment = event.fragment
                        if (asking != null) heard += fragment to (if (timed(fragment)) fragment.startMs else heard.lastOrNull()?.second ?: 0)
                        if (fragment.speaker != LiveFragment.Speaker.User) continue
                        userPieces++
                        // New words, said after the answer; without times to tell, any that come now.
                        val upTo = answeredUpTo
                        if (fragment.text.isNotBlank() && upTo != null && (upTo == 0L || !timed(fragment) || fragment.startMs > upTo)) {
                            answeredUpTo = null
                        }
                        // The voice answers a bare "stop" itself and never hands it over, so the whole utterance is
                        // judged once it settles: "stop" ends the call, "stop the container" is a request.
                        utterance.append(event.fragment.text)
                        settle?.cancel()
                        settle = launch {
                            delay(UTTERANCE_SETTLE_MS)
                            val said = utterance.toString()
                            utterance = StringBuilder()
                            if (isVoiceStopCommand(said)) {
                                ended.complete(null)
                                return@launch
                            }
                            // The voice may well talk on instead of handing the answer over: a clear one is taken
                            // as it is.
                            val asked = asking ?: return@launch
                            if (!judging.isLocked && answering != asked.id && VoiceAnswers.takesAsAnswer(asked, lastWords(putToThem = true))) {
                                taking = this@coroutineScope.launch { answerAsked(null, asked) }
                            }
                        }
                    }
                    is LiveEvent.Delegation -> {
                        val ask = handedOver(event)
                        val asked = asking
                        when {
                            // A change to the running task, or the end of it: not a new request.
                            event.action == HandOff.Cancel -> cancelTask()
                            event.action == HandOff.Steer && asked == null && session.state.value.running && delegation?.isActive == true ->
                                launch { steerTask(event.id, ask.prompt, ask.context) }
                            ask.prompt.isNotEmpty() && isVoiceStopCommand(ask.prompt) -> ended.complete(null)
                            // The answer to what Hermes asked, not a new request: the turn waiting on it goes on.
                            // Once one taken meanwhile is in, it's that one.
                            asked != null -> launch { answerAsked(event.id, asked) }
                            // Nothing said since the answer, yet: the same answer handed over again, unless new words
                            // come in late.
                            answeredUpTo != null -> launch {
                                withTimeoutOrNull(NEW_WORDS_WAIT_MS) { while (answeredUpTo != null) delay(POLL_MS) }
                                val again = delegationPrompt(contextWindow())
                                when {
                                    answeredUpTo != null -> aside(event.id, ALREADY_ANSWERED)
                                    isVoiceStopCommand(again.prompt) -> ended.complete(null)
                                    session.state.value.inputRequests.isNotEmpty() -> aside(event.id, WAITING_ELSEWHERE)
                                    else -> handedOver(event).let { delegate(event.id, it.prompt, it.context) }
                                }
                            }
                            // A new request would stop the turn that waits on an answer.
                            session.state.value.inputRequests.isNotEmpty() -> aside(event.id, WAITING_ELSEWHERE)
                            // A hand-off with no words the person said and no request named: nothing to ask Hermes.
                            handOff && ask.prompt.isEmpty() -> Unit
                            else -> delegate(event.id, ask.prompt, ask.context)
                        }
                    }
                    is LiveEvent.Failure -> {
                        onConnectionResult()
                        state.update { it.copy(error = event.message) }
                    }
                    is LiveEvent.Closed -> {
                        ended.complete(
                            if (event.reason == "closed") {
                                getString(Res.string.voice_error_live_ended)
                            } else if (event.reason == "session_limit") {
                                // ElevenLabs ends a call at its length cap: a normal end, not a lost connection.
                                getString(Res.string.voice_error_live_time_limit)
                            } else {
                                getString(Res.string.voice_error_live_ended_because, event.reason)
                            },
                        )
                        break
                    }
                    LiveEvent.Started -> {
                        onConnectionResult()
                        started.complete(Unit)
                    }
                    null -> Unit
                }
            }
            ended.complete(getString(Res.string.voice_error_live_dropped))
        }
        // A call the agent placed: the voice says why first, once it's up (it drops what comes earlier).
        if (opener != null) {
            launch {
                started.await()
                speakAside(opener, instruction = true)
            }
        }
        // A call that comes on while Hermes is still at a task in the chat (started mid-task, or called back after a
        // hang-up or a drop) joins that task: nothing goes to Hermes, the voice is told what runs, and the rest of the
        // turn is relayed as one this call asked for. Not a call the agent placed: the turn that rang is the caller,
        // and the opener says why. Before the asker below, so a question already waiting comes after the note.
        val joining = launch {
            started.await()
            val chat = session.state.value
            val joined = opener == null && chat.running && delegation == null
            if (joined) this@coroutineScope.join(chat)
            // The greeting left out for the task: said by the voice with one line that Hermes is still at it, or, the
            // task over by now, as it is.
            heldGreeting()?.let { greeting ->
                if (joined) speakAside(greetWhileWorking(greeting), instruction = true) else speakAside(greeting)
            }
        }
        // A question or an approval Hermes stops on goes to the voice to ask, once each; not before the voice is up,
        // which drops what comes earlier.
        // One at a time: the next waits until the last is answered. Looked at again now and then too, for an approval
        // held back while the phone was locked.
        val asker = launch {
            started.await()
            while (isActive) {
                val chat = session.state.value
                asking?.let { if (!waiting(it)) asking = null }
                if (asking == null) askNext(chat)
                withTimeoutOrNull(LOCK_CHECK_MS) { session.state.first { it !== chat } }
            }
        }
        try {
            ended.await()
        } finally {
            joining.cancel()
            started.cancel()
            asker.cancel()
            poll.cancel()
            reader.cancel()
            taking?.cancel()
            delegation?.cancel()
            call.send(LiveCommands.close())
            call.close()
        }
    }

    fun setMuted(muted: Boolean) {
        call.setMuted(muted)
        call.send(LiveCommands.mute(nextId(if (muted) "mute" else "unmute"), muted))
    }

    /** Shows [fragment] as captions: the speaker's words so far, or theirs anew once the other one spoke. */
    private fun caption(fragment: LiveFragment) = state.update {
        val voice = fragment.speaker == LiveFragment.Speaker.Assistant
        val words = (if (it.caption != null && it.captionIsVoice == voice) it.caption + fragment.text else fragment.text).trimStart()
        // The tail that fits, from a word's start.
        val shown = if (words.length <= CAPTION_CHARS) words else "…" + words.takeLast(CAPTION_CHARS).substringAfter(' ')
        it.copy(caption = shown.ifBlank { null }, captionIsVoice = voice)
    }

    /** The recent conversation, oldest first: the last five minutes, at most 80 pieces. */
    private fun contextWindow(): List<LiveFragment> {
        val last = transcript.lastOrNull() ?: return emptyList()
        return transcript.filter { it.endMs >= last.endMs - CONTEXT_WINDOW_MS }.takeLast(CONTEXT_FRAGMENTS)
    }

    /**
     * What a handover asks Hermes: the person's own words, with the exchange around them. A hand-off tool also names
     * the model's restated request: it stands in when their words aren't there, and rides along in the context
     * otherwise (Desktop's `delegationTurn`).
     */
    private fun handedOver(event: LiveEvent.Delegation): DelegationPrompt {
        val heard = delegationPrompt(contextWindow())
        val said = heard.prompt.takeIf { contextWindow().any { it.speaker == LiveFragment.Speaker.User && it.text.isNotBlank() } }.orEmpty()
        val restated = event.request?.replace(WHITESPACE, " ")?.trim().orEmpty()
        if (!handOff) return heard
        val prompt = said.ifEmpty { restated }
        val restatement = if (said.isNotEmpty() && restated.isNotEmpty() && restated != said) "\nVoice assistant's restatement of the request: $restated" else ""
        return DelegationPrompt(prompt, heard.context + restatement)
    }

    /** `cancel_hermes`: the running turn stops, and nothing more of its answer is said. */
    private fun CoroutineScope.cancelTask() {
        val running = session.state.value.running
        // Asked how it's going after this, the voice knows it's off, not still running.
        if (running || delegation?.isActive == true) send(LiveCommands.thinking(nextId("think"), delegationId, TaskStatusNotes.STOPPED))
        delegation?.cancel()
        delegationId = null
        state.update { it.copy(working = null) }
        send(LiveCommands.dropRelayed())
        if (running) launch { session.interrupt() }
    }

    /**
     * `steer_hermes`: the change goes into the running turn (`session.steer`), whose reply keeps streaming to the
     * voice. A turn that won't take it gets it as a new request.
     */
    private suspend fun CoroutineScope.steerTask(id: String, prompt: String, context: String) {
        if (prompt.isEmpty()) return
        if (session.steer(prompt, fallbackToPrompt = false) != SendOutcome.Sent) delegate(id, prompt, context)
    }

    private fun CoroutineScope.delegate(id: String, prompt: String, context: String) {
        delegation?.cancel()
        // What was still waiting to be said of the request this replaces isn't.
        if (handOff && delegationId != null) send(LiveCommands.dropRelayed())
        delegationId = id
        // The request it replaces doesn't clear its tool once it's no longer the current one.
        state.update { it.copy(working = null) }
        delegation = launch {
            try {
                answer(id, prompt, context)
            } finally {
                if (delegationId == id) {
                    delegationId = null
                    state.update { it.copy(working = null) }
                }
            }
        }
    }

    /** Sends the request to Hermes and feeds the reply to the voice as it streams. */
    private suspend fun answer(id: String, prompt: String, context: String) {
        val requestedAt = clock()
        val sent = session.stopAndSubmit(prompt, voiceLive = VoiceLiveTurn(context)).outcome
        if (sent != SendOutcome.Sent) {
            speak(id, getString(Res.string.voice_said_unreachable))
            state.update { it.copy(error = session.state.value.error ?: getString(Res.string.voice_error_send_to_hermes)) }
            return
        }
        // The prompt just sent. A history reload swaps its key for its stored row's; then it's the last prompt.
        val askedKey = session.state.value.messages.lastOrNull { it is ChatMessage.User }?.key
        fun queued(chat: ChatState) = chat.messages.any { it.key == askedKey && it is ChatMessage.User && it.queued }
        // A prompt queued behind a turn that wouldn't stop: that turn isn't its answer. Its own turn starts
        // once that one ends, or the prompt was dropped (a Stop in the chat drops the queue).
        if (queued(session.state.value)) {
            send(LiveCommands.thinking(nextId("think"), id, TaskStatusNotes.QUEUED))
            session.state.first { !queued(it) || !it.running }
            withTimeoutOrNull(TURN_START_MS) { session.state.first { !queued(it) } }
            val chat = session.state.value
            when {
                queued(chat) -> return send(LiveCommands.thinking(nextId("think"), id, TaskStatusNotes.STILL_QUEUED))
                chat.messages.none { it.key == askedKey } -> return send(LiveCommands.thinking(nextId("think"), id, TaskStatusNotes.DROPPED))
            }
        }
        withTimeoutOrNull(TURN_START_MS) { session.state.first { it.running } }
        relayTurn(id, askedKey, requestedAt = requestedAt)
    }

    /**
     * Joins the turn [chat] is running, which no request of this call started: the call came on mid-task. Nothing goes
     * to Hermes. The voice is told, as a quiet note, what the task is (the chat's last prompt, shortened), how long it
     * has run and which model; then the turn is relayed as a delegated one is, with its status notes.
     *
     * What of its reply was written before the call came on isn't said: each reply's whole sentences so far count as
     * said, and a sentence still being written is said from its start once it's whole. Should none of the answer be
     * said by the turn's end, the voice says it's done and offers to read it, rather than reading a backlog unasked.
     */
    private fun CoroutineScope.join(chat: ChatState) {
        val prompt = chat.messages.lastOrNull { it is ChatMessage.User && !it.queued } as? ChatMessage.User
        val elapsed = chat.turnStartedAtMillis?.let { (wallClock() - it).coerceAtLeast(0) }
        val askedKey = prompt?.key
        val from = if (askedKey == null) -1 else chat.messages.indexOfFirst { it.key == askedKey }
        val written = chat.messages.drop(from + 1).filterIsInstance<ChatMessage.Assistant>().map { reply ->
            if (reply.streaming) reply.text.substring(0, speakableCut(reply.text)) else reply.text
        }
        val wroteAny = written.any { speakableText(it).isNotBlank() }
        send(LiveCommands.thinking(nextId("think"), null, TaskStatusNotes.joined(prompt?.text, elapsed, chat.model, wroteAny)))
        // Its own request, as a hand-over's turn is. A hand-off voice keeps the relayed lines of each turn apart by
        // id; GPT-Live only knows the ids of its own delegations, so there it goes under none.
        val id = if (handOff) nextId("joined") else null
        delegationId = id
        delegation = launch {
            try {
                relayTurn(id, askedKey, written, requestedAt = clock() - (elapsed ?: 0), startTold = true, joined = true)
            } finally {
                if (delegationId == id) {
                    delegationId = null
                    state.update { it.copy(working = null) }
                }
            }
        }
    }

    /**
     * Feeds the voice the replies to the prompt [askedKey] as they stream, until its turn ends. [alreadySaid] is
     * what of each reply was there before, not to be said again.
     *
     * Meanwhile the voice gets quiet status notes ([TaskStatusNotes]) from what the chat shows of the turn, to answer
     * "how is it going?" from: that it started, then what Hermes does each time that changed, at most one per
     * [STATUS_NOTE_MIN_INTERVAL_MS], and how it ended. A note never makes the voice speak.
     */
    private suspend fun relayTurn(
        id: String?,
        askedKey: String?,
        alreadySaid: List<String> = emptyList(),
        requestedAt: Long = clock(),
        /** The voice was already told this turn started (it goes on after an answer). */
        startTold: Boolean = false,
        /** The call came on mid-turn ([join]): an answer none of which was said is offered at its end, not read out. */
        joined: Boolean = false,
    ): Unit = coroutineScope {
        fun asked(chat: ChatState) = chat.messages.indexOfFirst { it.key == askedKey }.takeIf { it >= 0 }
            ?: chat.messages.indexOfLast { it is ChatMessage.User }
        fun replies(chat: ChatState): List<ChatMessage.Assistant> {
            val asked = asked(chat)
            return if (asked < 0) emptyList() else chat.messages.drop(asked + 1).filterIsInstance<ChatMessage.Assistant>()
        }
        // The markdown spoken so far of each reply of the turn, in order. A reply reloaded from history that
        // no longer starts with it counts as spoken, so nothing is said twice.
        val spoken = alreadySaid.toMutableList()
        var spokeAny = false
        var tool: String? = null
        // The quiet notes, beside the reply: the start once, then what Hermes does whenever it changed, spaced out.
        val reporter = launch {
            if (!session.state.value.running) return@launch
            // GPT-Live drops its own spoken acknowledgement on any note: the first waits for it to start.
            if (!handOff) delay(GPT_LIVE_NOTE_HOLD_MS - (clock() - requestedAt))
            if (!startTold) {
                val chat = session.state.value
                if (!chat.running) return@launch
                send(LiveCommands.thinking(nextId("think"), id, TaskStatusNotes.started(chat.model)))
            }
            // The start (or, after an answer, that Hermes carries on) says it's at it: that it's thinking, with nothing
            // else new, would only repeat it.
            var told = NOTHING_YET
            while (true) {
                delay(STATUS_NOTE_MIN_INTERVAL_MS)
                var progress = told
                val chat = session.state.first { chat ->
                    progress = taskProgress(chat, replies(chat))
                    !chat.running || progress != told
                }
                if (!chat.running) return@launch
                send(LiveCommands.thinking(nextId("think"), id, TaskStatusNotes.working(progress, clock() - requestedAt)))
                told = progress
            }
        }
        try {
            session.state.first { chat ->
                val replies = replies(chat)
                val running = replies.lastOrNull()?.tools?.lastOrNull { it.running }?.let { it.detail ?: it.name }
                // The chip follows the tool running now, and goes once it's done.
                if (running != tool) {
                    tool = running
                    state.update { it.copy(working = running) }
                }
                replies.forEachIndexed { i, reply ->
                    val before = spoken.getOrNull(i).orEmpty()
                    val from = if (reply.text.startsWith(before)) before.length else reply.text.length
                    // A reply still streaming goes a whole sentence at a time; a finished one goes to its end.
                    val end = maxOf(from, if (reply.streaming && chat.running) speakableCut(reply.text) else reply.text.length)
                    if (end > from) spokeAny = speak(id, reply.text.substring(from, end)) || spokeAny
                    if (i < spoken.size) spoken[i] = reply.text.substring(0, end) else spoken += reply.text.substring(0, end)
                }
                if (!chat.running) {
                    reporter.cancel()
                    val last = replies.lastOrNull()
                    // Joined mid-turn, and none of the answer was said: that it's done, offered, not read out unasked.
                    val unread = joined && !spokeAny && last != null && last.outcome != TurnOutcome.Interrupted &&
                        last.outcome != TurnOutcome.Error && speakableText(last.text).isNotBlank()
                    send(LiveCommands.thinking(nextId("think"), id, if (unread) TaskStatusNotes.finishedUnread(speakableText(last!!.text)) else TaskStatusNotes.ended(chat, replies, spokeAny)))
                    if (unread) aside(id, FINISHED_WHILE_JOINED, instruction = true)
                }
                !chat.running
            }
        } finally {
            reporter.cancel()
        }
    }

    /** Hands the voice the next question or approval [chat] waits on to ask, or says why it can't. */
    private suspend fun askNext(chat: ChatState) {
        val request = chat.inputRequests.firstOrNull { VoiceAnswers.canAsk(it) && it.id !in announced } ?: return
        // From a locked phone an approval isn't taken; it's asked once the phone is unlocked.
        if (request is InputRequest.Approval && lock.locked()) {
            if (request.id !in heldBack) speakAside(getString(Res.string.voice_said_unlock_for_approval))
            heldBack += request.id
            return
        }
        announced += request.id
        // Several questions at once are too many to take by ear.
        val prompt = askPrompt(request) ?: return speakAside(getString(Res.string.voice_said_questions_in_chat))
        if (!steered) send(LiveCommands.instructions(nextId("steer"), ASKING_INSTRUCTIONS))
        steered = true
        heard.clear()
        asking = request
        // Kept in English with the question it leads into: VoiceAnswers asks and understands answers in English only.
        speakAside("Hermes needs an answer before it goes on. $prompt")
    }

    /**
     * The person's last words in [heard], in the call's order: what they said after the voice last spoke before them.
     * The voice answering them doesn't cut them short, even when its words came first. [putToThem]: only once the voice
     * asked them something before those words. The end of what it said before it was given the question can still
     * come in after, and a "yeah" to that isn't the answer.
     */
    private fun lastWordsSaid(putToThem: Boolean = false): List<LiveFragment> {
        // Stable: pieces at the same time keep the order they came in.
        val inOrder = heard.sortedBy { it.second }.map { it.first }.filter { it.text.isNotBlank() }
        val last = inOrder.indexOfLast { it.speaker == LiveFragment.Speaker.User }
        if (last < 0) return emptyList()
        val voice = inOrder.subList(0, last).indexOfLast { it.speaker != LiveFragment.Speaker.User }
        // Only what's said after the voice asked: words from before it, late to come in, aren't the answer.
        if (voice < 0) return emptyList()
        if (putToThem && !askedThem(inOrder.subList(0, voice + 1))) return emptyList()
        return inOrder.subList(voice + 1, last + 1)
    }

    /**
     * Whether the voice, in [said], put the question to them: it asked something, and for an approval it offered an
     * answer too. "Want me to keep you posted?", left over from before, isn't asking for the approval.
     */
    private fun askedThem(said: List<LiveFragment>): Boolean {
        val voice = said.filter { it.speaker != LiveFragment.Speaker.User }.joinToString("") { it.text }
        if ('?' !in voice) return false
        if (asking !is InputRequest.Approval) return true
        val words = voice.lowercase().split(NOT_A_WORD).toSet()
        return APPROVAL_CUES.any { it in words }
    }

    /** Whether [fragment] says when in the call it was said. */
    private fun timed(fragment: LiveFragment) = fragment.startMs > 0 || fragment.endMs > 0

    private fun lastWords(putToThem: Boolean = false): String = lastWordsSaid(putToThem).joinToString("") { it.text }

    /** Whether [request] still waits on an answer. */
    private fun waiting(request: InputRequest) = session.state.value.inputRequests.any { it.id == request.id }

    /**
     * Takes the request the voice handed over as the answer to [request], the one it was given to ask, in the
     * person's own words: never the voice's paraphrase, which may restate an earlier request as if it were the
     * answer. Their words may still be on the way when the voice hands over; with none, or none that are clear, it's
     * asked again. Never a new request either: one handed over twice, or after the answer came from the screen,
     * would stop the turn that just got its answer. With no [id] the voice didn't hand anything over: what the person
     * said is taken as it is ([VoiceAnswers.takesAsAnswer]), and nothing is said when it's already in.
     */
    private suspend fun answerAsked(id: String?, request: InputRequest) {
        judging.lock()
        var judged = false
        fun letGo() {
            if (!judged) judging.unlock()
            judged = true
        }
        try {
            judgeAnswer(id, request, ::letGo)
        } finally {
            letGo()
        }
    }

    /** [answerAsked] while it judges; [sent] once the answer is in, or isn't going. */
    private suspend fun judgeAnswer(id: String?, request: InputRequest, sent: () -> Unit) {
        fun alreadyAnswered() {
            if (id != null) aside(id, ALREADY_ANSWERED)
        }
        if (!waiting(request) || answering == request.id) return alreadyAnswered()
        withTimeoutOrNull(WORDS_WAIT_MS) { while (lastWords().isBlank()) delay(POLL_MS) }
        // Not a word before they stop: "yes… but not on prod" isn't a yes.
        withTimeoutOrNull(MAX_ANSWER_MS) {
            do {
                val pieces = userPieces
                delay(UTTERANCE_SETTLE_MS)
            } while (userPieces != pieces)
        }
        if (asking?.id != request.id || !waiting(request) || answering == request.id) return alreadyAnswered()
        if (request is InputRequest.Approval && lock.locked()) {
            return aside(id, "The phone locked. Ask the user to unlock it, then to say it again.")
        }
        // Taken without a handover only once the voice asked: else it's the voice's to hand over.
        val words = lastWordsSaid(putToThem = id == null)
        if (id == null && words.isEmpty()) return
        val said = words.joinToString("") { it.text }.trim()
        val wasHeard = heard.toList()
        heard.clear()
        val answer = when (request) {
            is InputRequest.Approval -> VoiceAnswers.approval(request, said)?.let(InputAnswers::approval)
            is InputRequest.Clarify -> VoiceAnswers.clarify(request.questions.single(), said)
                .takeIf { it.isNotEmpty() }
                ?.let { InputAnswers.clarify(request, listOf(it)) }
            else -> null
        }
        if (answer == null) return aside(id, "That wasn't clear. ${askPrompt(request)}")
        // Before the answer goes: the turn's replies so far were there before it, and aren't said again.
        val askedKey = session.state.value.messages.lastOrNull { it is ChatMessage.User }?.key
        val before = session.state.value.messages.let { messages ->
            val from = messages.indexOfLast { it.key == askedKey }
            messages.drop(from + 1).filterIsInstance<ChatMessage.Assistant>().map { it.text }
        }
        answering = request.id
        val answered = try {
            session.answer(request, answer)
        } finally {
            answering = null
        }
        if (answered) {
            asking = null
            answeredUpTo = words.maxOf { it.endMs }
        } else {
            // A handover of the same words, waiting meanwhile, tries them again.
            heard.addAll(0, wasHeard)
        }
        sent()
        if (!answered) {
            // Still asking: what's said next is another go at the answer, not a request that stops the turn.
            aside(id, "The answer couldn't reach Hermes. Ask the user to say it again.")
            state.update { it.copy(error = session.state.value.error ?: getString(Res.string.voice_error_send_answer)) }
            return
        }
        send(LiveCommands.thinking(nextId("think"), id, TaskStatusNotes.ANSWERED))
        // A turn no request of this call started (the one that rang): what it says next goes to the voice too.
        if (delegation?.isActive == true) return
        delegationId = id
        delegation = currentCoroutineContext().job
        try {
            relayTurn(id, askedKey, before, startTold = true)
        } finally {
            if (delegationId == id) {
                delegationId = null
                state.update { it.copy(working = null) }
            }
        }
    }

    /** What the voice asks for [request]; null for one it can't take by ear. */
    private fun askPrompt(request: InputRequest): String? = when {
        request is InputRequest.Approval -> VoiceAnswers.approvalPrompt(request)
        // The gateway sends even a lone question as a batch of one.
        request is InputRequest.Clarify && request.questions.size == 1 -> VoiceAnswers.questionPrompt(request.questions.single())
        else -> null
    }

    /**
     * Tells the voice something outside any request's result, for it to say in its own words. [instruction]: [content]
     * tells the voice what to do, rather than what to say.
     */
    private fun speakAside(content: String, instruction: Boolean = false) = aside(delegationId, content, instruction)

    /**
     * GPT-Live says commentary in its own words; a hand-off voice says it as it is, so there it goes as an instruction
     * it answers.
     */
    private fun aside(delegationId: String?, content: String, instruction: Boolean = false) = when {
        !handOff -> send(LiveCommands.commentary(nextId("say"), delegationId, content))
        instruction -> send(LiveCommands.nudge(nextId("nudge"), content))
        else -> send(LiveCommands.nudge(nextId("nudge"), "Tell the user this now, in your own words: $content"))
    }

    /** Hands [markdown] to the voice as it should sound; false when none of it is speakable. */
    private fun speak(delegationId: String?, markdown: String): Boolean {
        val chunks = commentaryChunks(speakableText(markdown))
        for (chunk in chunks) send(LiveCommands.commentary(nextId("say"), delegationId, chunk))
        return chunks.isNotEmpty()
    }

    private fun send(event: String) {
        call.send(event)
    }

    private fun nextId(prefix: String) = "${prefix}_${++eventSeq}"

    private companion object {
        const val POLL_MS = 100L
        const val UTTERANCE_SETTLE_MS = 1_500L
        const val TURN_START_MS = 15_000L
        const val CONTEXT_WINDOW_MS = 5 * 60_000L
        const val CONTEXT_FRAGMENTS = 80
        const val MAX_FRAGMENTS = 2_000
        const val KEPT_FRAGMENTS = 1_500
        const val CAPTION_CHARS = 140
        /** How long the person's words may trail the voice handing their answer over. */
        const val WORDS_WAIT_MS = 2_000L
        /** The longest an answer is waited on to be finished. */
        const val MAX_ANSWER_MS = 20_000L
        /** How long a handover right after an answer waits for words of its own before it's taken as that answer. */
        const val NEW_WORDS_WAIT_MS = 4_000L
        const val LOCK_CHECK_MS = 1_000L
        val WHITESPACE = Regex("""\s+""")
        /** Words a voice asking for an approval offers as its answers. */
        val APPROVAL_CUES = setOf("yes", "no", "approve", "allow", "deny")
        val NOT_A_WORD = Regex("[^\\p{L}]+")
        const val ALREADY_ANSWERED = "Hermes already has that answer."
        /** A call that joined a turn whose answer, all written before or while it came on, wasn't read out. */
        const val FINISHED_WHILE_JOINED = "Hermes just finished the request it was working on when the user came on " +
            "the call. Tell them so in one short sentence, in your own words, and ask whether they want to hear the " +
            "result. Don't read it out unless they say yes."

        /** The greeting the voice was kept from opening with, as it joins a running task. */
        fun greetWhileWorking(greeting: String) = "Greet the user briefly, as in: \"$greeting\". Then add, in one short " +
            "sentence of your own, that Hermes is still working on their earlier request."
        const val WAITING_ELSEWHERE = "Hermes is waiting on an answer in the chat, so it can't take a new request until then."
        const val ASKING_INSTRUCTIONS = "When Hermes needs an answer from the user (an approval or a question), ask it in your own " +
            "words with every option it offers, then hand the user's reply over to Hermes as it is, without answering for them."
    }
}

/** Milliseconds since it was made, on the monotonic clock. */
internal fun monotonicClock(): () -> Long {
    val start = TimeSource.Monotonic.markNow()
    return { start.elapsedNow().inWholeMilliseconds }
}
