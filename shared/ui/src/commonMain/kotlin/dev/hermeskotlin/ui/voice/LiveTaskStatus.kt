package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.core.chat.toolInProgress

/*
 * The quiet status notes a live call's voice gets about the Hermes turn it delegated, so it can answer "how is it going",
 * "what are you doing" and "which model" truthfully. Everything in them comes from the chat's own state; nothing is
 * guessed. They go as `session.thinking.append`: GPT-Live takes them as context it doesn't say on arrival, and the
 * ElevenLabs call adds them as a `[Task status]` item without asking for a response. Neither makes the voice speak.
 */

/**
 * What the app knows about the running turn, compared as a whole to tell whether anything changed. The time it has run
 * is kept out, so a clock ticking on isn't news.
 */
internal data class TaskProgress(
    /** The tool running now, in words ("Searching the web: weather Chicago"); null when none is. */
    val step: String?,
    /** No tool runs and the reply's current response has text: Hermes is writing its answer. */
    val writing: Boolean,
    /** Tool calls of the turn that have ended. Counted as taken, never as finished parts of the task. */
    val stepsTaken: Int,
    /** Subagents of this chat running now. */
    val subagents: Int,
    /** The turn's live plan, done of total, when it keeps one. */
    val planDone: Int?,
    val planTotal: Int?,
)

/** [replies]: the turn's replies so far, oldest first. */
internal fun taskProgress(chat: ChatState, replies: List<ChatMessage.Assistant>): TaskProgress {
    val last = replies.lastOrNull()
    val tool = last?.tools?.lastOrNull { it.running }
    val plan = chat.todos?.takeIf { chat.todosLive && it.total > 0 }
    // The text after the last tool is the response being written now; before any tool, the whole reply.
    val responseFrom = chat.responseStart?.takeIf { it.replyKey == last?.key }?.offset ?: 0
    val writing = tool == null && last != null && last.streaming &&
        last.text.substring(responseFrom.coerceIn(0, last.text.length)).isNotBlank()
    return TaskProgress(
        step = tool?.let { t ->
            val detail = t.detail?.let(::clipped)
            if (detail != null) "${toolInProgress(t.name)}: $detail" else toolInProgress(t.name)
        },
        writing = writing,
        stepsTaken = replies.sumOf { reply -> reply.tools.count { !it.running } },
        subagents = chat.subagents.count { it.status.live },
        planDone = plan?.done,
        planTotal = plan?.total,
    )
}

/**
 * The notes themselves: each one sentence after a label that says it isn't to be read out (on Desktop GPT-Live read an
 * unlabelled one aloud), and none reads like a result: steps are "taken", never "done".
 */
internal object TaskStatusNotes {
    const val LABEL = "Status (do not read out):"

    /** The turn is running. [model]: the one the chat is set to, as the gateway reported it. */
    fun started(model: String?): String = "$LABEL Hermes has started on the request (${whichModel(model)}); nothing is finished yet."

    /**
     * The call came on while a turn was already running (a call started mid-task, or the person called back after
     * hanging up): what it is ([prompt], the chat's last prompt, shortened), how long it has run, and which model.
     * [written]: part of the answer was written before the call came on; it isn't handed over to say.
     */
    fun joined(prompt: String?, elapsedMs: Long?, model: String?, written: Boolean = false): String {
        val what = prompt?.let(::shortened)?.let { "\"$it\"" } ?: "one whose wording isn't known here"
        val time = elapsedMs?.let { "it has run for ${duration(it)}" } ?: "how long it has run isn't known"
        val before = if (written) " Part of its answer was written before the call; that part is in the chat, and only what Hermes writes from now on will be handed to you to say." else ""
        return "$LABEL the user came on the call while Hermes was already working on an earlier request, $what; " +
            "$time, and ${whichModel(model)}; nothing is finished yet.$before"
    }

    private fun whichModel(model: String?): String = clipped(model.orEmpty())
        ?.let { "the chat is set to the model $it" }
        ?: "which model it uses isn't known here, so don't name one"

    fun working(progress: TaskProgress, elapsedMs: Long): String {
        val doing = when {
            progress.step != null -> "Hermes is running a tool (${progress.step})"
            progress.writing -> "Hermes is writing its answer"
            else -> "Hermes is thinking, with no tool running"
        }
        val parts = buildList {
            add(doing)
            add("${duration(elapsedMs)} since the request")
            if (progress.stepsTaken > 0) add("${progress.stepsTaken} tool step${if (progress.stepsTaken == 1) "" else "s"} taken so far")
            if (progress.planTotal != null) add("${progress.planDone} of ${progress.planTotal} planned steps through")
            if (progress.subagents > 0) add("${progress.subagents} subagent${if (progress.subagents == 1) "" else "s"} working")
        }
        return "$LABEL ${parts.joinToString(", ")}; the task is not finished yet."
    }

    const val QUEUED = "$LABEL the request is waiting in Hermes's queue behind another task and hasn't started."
    const val STILL_QUEUED = "$LABEL that request is still waiting in Hermes's queue."
    const val DROPPED = "$LABEL that request was dropped before Hermes ran it."
    const val ANSWERED = "$LABEL Hermes has the user's answer and carries on; nothing is finished yet."
    const val FINISHED = "$LABEL Hermes has finished the request; its answer is what was handed over to say, and it is not still in progress."
    const val FINISHED_SILENT = "$LABEL Hermes finished the request without a spoken result; it is not still in progress."

    /**
     * A turn the call joined mid-way ended, and none of its answer was read out: [answer] is it, as it would be said,
     * cut short, for the voice to read on request.
     */
    fun finishedUnread(answer: String): String {
        val text = answer.replace(WHITESPACE, " ").trim()
        val shown = if (text.length <= ANSWER_CHARS) text else text.take(ANSWER_CHARS).substringBeforeLast(' ') + " … (the rest is in the chat)"
        return "$LABEL Hermes has finished the request; it is not still in progress. Its answer, not read out yet, " +
            "only to read if the user asks for it: $shown"
    }
    const val STOPPED = "$LABEL the request was stopped before Hermes finished it; nothing more is coming for it."

    fun failed(error: String?): String {
        val why = error?.let(::clipped)?.let { ": $it" }.orEmpty()
        return "$LABEL the request failed before Hermes finished it$why."
    }

    /** How the turn ended, from its last reply and the chat. [spoke]: some of its answer went to the voice. */
    fun ended(chat: ChatState, replies: List<ChatMessage.Assistant>, spoke: Boolean): String {
        val last = replies.lastOrNull()
        return when {
            last?.outcome == TurnOutcome.Interrupted -> STOPPED
            last?.outcome == TurnOutcome.Error -> failed(last.error ?: chat.error)
            last == null && chat.error != null -> failed(chat.error)
            spoke -> FINISHED
            else -> FINISHED_SILENT
        }
    }

    private fun duration(ms: Long): String {
        val seconds = (ms / 1000).coerceAtLeast(0)
        return if (seconds < 60) "$seconds seconds" else "${seconds / 60} min ${seconds % 60} s"
    }
}

/** Nothing to report beyond the start: no tool, no answer being written, no steps, plan or subagents. */
internal val NOTHING_YET = TaskProgress(step = null, writing = false, stepsTaken = 0, subagents = 0, planDone = null, planTotal = null)

private fun clipped(text: String): String? = text.replace(WHITESPACE, " ").trim().take(DETAIL_CHARS).takeIf { it.isNotEmpty() }

/** [text] on one line, cut at a word to [PROMPT_CHARS] with an ellipsis; null when blank. */
private fun shortened(text: String): String? {
    val line = text.replace(WHITESPACE, " ").trim().takeIf { it.isNotEmpty() } ?: return null
    if (line.length <= PROMPT_CHARS) return line
    val cut = line.take(PROMPT_CHARS)
    return cut.substringBeforeLast(' ', cut).trimEnd(',', ';', ':', ' ') + "…"
}

private val WHITESPACE = Regex("""\s+""")
private const val DETAIL_CHARS = 80
private const val PROMPT_CHARS = 120
/** The most of an unread answer a note carries; a status note stays one conversation item of modest size. */
private const val ANSWER_CHARS = 1_000

/**
 * At most one status note per this interval while a turn runs, and only when what Hermes does changed: each is a
 * conversation item the voice model pays for. The one saying how the turn ended isn't held back.
 */
internal const val STATUS_NOTE_MIN_INTERVAL_MS = 5_000L

/** GPT-Live drops its own pending spoken acknowledgement on any note: its first waits this long after the request. */
internal const val GPT_LIVE_NOTE_HOLD_MS = 2_500L
