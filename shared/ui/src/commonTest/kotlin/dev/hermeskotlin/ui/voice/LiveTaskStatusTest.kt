package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.ResponseStart
import dev.hermeskotlin.core.chat.Subagent
import dev.hermeskotlin.core.chat.SubagentStatus
import dev.hermeskotlin.core.chat.TodoItem
import dev.hermeskotlin.core.chat.TodoList
import dev.hermeskotlin.core.chat.TodoStatus
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.chat.TurnOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The status notes a live call's voice gets about a running Hermes turn: built from the chat alone, never a result. */
class LiveTaskStatusTest {

    private fun reply(text: String = "", tools: List<ToolActivity> = emptyList(), streaming: Boolean = true, outcome: TurnOutcome? = null, error: String? = null) =
        ChatMessage.Assistant("r1", text = text, tools = tools, streaming = streaming, outcome = outcome, error = error)

    @Test
    fun theStartNamesTheChatsModelOnlyWhenTheGatewaySaidWhichItIs() {
        assertEquals(
            "Status (do not read out): Hermes has started on the request (the chat is set to the model claude-test-1); nothing is finished yet.",
            TaskStatusNotes.started("claude-test-1"),
        )
        // No model known: the voice is told not to name one, rather than left to guess.
        for (unknown in listOf(null, "", "  ")) {
            val note = TaskStatusNotes.started(unknown)
            assertTrue("isn't known here, so don't name one" in note, note)
            assertFalse("model claude" in note, note)
        }
    }

    @Test
    fun progressComesFromTheRunningToolTheStepsTakenThePlanAndSubagents() {
        val chat = ChatState(
            running = true,
            todosLive = true,
            todos = TodoList(
                listOf(
                    TodoItem("1", "Find", TodoStatus.Completed),
                    TodoItem("2", "Read", TodoStatus.InProgress),
                    TodoItem("3", "Gone", TodoStatus.Cancelled),
                    TodoItem("4", "Write", TodoStatus.Pending),
                ),
                revision = 1,
            ),
            subagents = listOf(Subagent("s1", status = SubagentStatus.Running), Subagent("s2", status = SubagentStatus.Done)),
        )
        val tools = listOf(
            ToolActivity("t1", "web_search", detail = "weather Chicago"),
            ToolActivity("t2", "terminal", detail = "df   -h\n", running = true),
        )
        val progress = taskProgress(chat, listOf(reply(tools = tools)))
        assertEquals(TaskProgress(step = "Running a command: df -h", writing = false, stepsTaken = 1, subagents = 1, planDone = 1, planTotal = 3), progress)
        assertEquals(
            "Status (do not read out): Hermes is running a tool (Running a command: df -h), 1 min 5 s since the request, " +
                "1 tool step taken so far, 1 of 3 planned steps through, 1 subagent working; the task is not finished yet.",
            TaskStatusNotes.working(progress, 65_400),
        )
        // A plan kept from an earlier turn isn't this one's.
        assertNull(taskProgress(chat.copy(todosLive = false), listOf(reply(tools = tools))).planTotal)
    }

    @Test
    fun withNoToolRunningHermesIsThinkingUntilTheResponseAfterItsLastToolHasText() {
        val tools = listOf(ToolActivity("t1", "web_search"))
        // Text before the last tool is the turn's earlier response, not the answer being written.
        val before = reply(text = "Let me look. ", tools = tools)
        val chat = ChatState(running = true, responseStart = ResponseStart("r1", offset = before.text.length))
        val thinking = taskProgress(chat, listOf(before))
        assertFalse(thinking.writing)
        assertEquals(
            "Status (do not read out): Hermes is thinking, with no tool running, 4 seconds since the request, 1 tool step taken so far; the task is not finished yet.",
            TaskStatusNotes.working(thinking, 4_999),
        )
        val writing = taskProgress(chat, listOf(before.copy(text = before.text + "It's sunny")))
        assertTrue(writing.writing)
        assertTrue(TaskStatusNotes.working(writing, 1_000).contains("Hermes is writing its answer"))
        // A tool running is what Hermes does, whatever text came before.
        assertFalse(taskProgress(chat, listOf(before.copy(text = "x", tools = tools + ToolActivity("t2", "read_file", running = true)))).writing)
    }

    @Test
    fun theEndSaysWhetherItFinishedFailedOrWasStopped() {
        val chat = ChatState()
        assertEquals(TaskStatusNotes.FINISHED, TaskStatusNotes.ended(chat, listOf(reply("Sunny.", streaming = false, outcome = TurnOutcome.Complete)), spoke = true))
        assertEquals(TaskStatusNotes.FINISHED_SILENT, TaskStatusNotes.ended(chat, listOf(reply(streaming = false, outcome = TurnOutcome.Complete)), spoke = false))
        assertEquals(TaskStatusNotes.STOPPED, TaskStatusNotes.ended(chat, listOf(reply("Half", streaming = false, outcome = TurnOutcome.Interrupted)), spoke = true))
        assertEquals(
            "Status (do not read out): the request failed before Hermes finished it: Provider overloaded.",
            TaskStatusNotes.ended(chat, listOf(reply(streaming = false, outcome = TurnOutcome.Error, error = "Provider overloaded")), spoke = false),
        )
        // A turn that failed before any reply.
        assertEquals(
            "Status (do not read out): the request failed before Hermes finished it: No credits.",
            TaskStatusNotes.ended(chat.copy(error = "No credits"), emptyList(), spoke = false),
        )
    }

    @Test
    fun everyNoteIsLabelledAndNoneSaysAPartIsDone() {
        val progress = TaskProgress(step = "Reading a file: notes.md", writing = false, stepsTaken = 3, subagents = 0, planDone = 2, planTotal = 5)
        val notes = listOf(
            TaskStatusNotes.started("m"), TaskStatusNotes.started(null), TaskStatusNotes.working(progress, 12_000),
            TaskStatusNotes.working(NOTHING_YET, 0), TaskStatusNotes.QUEUED, TaskStatusNotes.STILL_QUEUED, TaskStatusNotes.DROPPED,
            TaskStatusNotes.ANSWERED, TaskStatusNotes.STOPPED, TaskStatusNotes.failed(null),
        )
        for (note in notes) {
            assertTrue(note.startsWith(TaskStatusNotes.LABEL), note)
            // One sentence: it ends there, and nowhere before.
            val body = note.removePrefix(TaskStatusNotes.LABEL)
            assertTrue(body.endsWith("."), note)
            assertFalse(Regex("""[.!?] """).containsMatchIn(body), note)
            for (claim in listOf("steps done", "is done", "completed", "ready")) assertFalse(claim in note, "$claim in $note")
        }
    }

    @Test
    fun theNoteForACallThatJoinsARunningTaskSaysWhatHowLongAndWhichModel() {
        assertEquals(
            "Status (do not read out): the user came on the call while Hermes was already working on an earlier request, " +
                "\"Back up the photos\"; it has run for 2 min 5 s, and the chat is set to the model test-model-7; nothing is finished yet.",
            TaskStatusNotes.joined("Back up\n the photos", 125_000, "test-model-7"),
        )
        val unknown = TaskStatusNotes.joined(null, null, null, written = true)
        assertTrue("one whose wording isn't known here" in unknown && "how long it has run isn't known" in unknown && "don't name one" in unknown, unknown)
        assertTrue(unknown.endsWith("only what Hermes writes from now on will be handed to you to say."), unknown)
        // A long prompt is cut at a word.
        val long = TaskStatusNotes.joined("word ".repeat(60), 1_000, null)
        assertTrue("word word…\";" in long, long)
    }

    @Test
    fun anAnswerNotReadOutGoesInTheEndNoteToReadOnRequest() {
        val note = TaskStatusNotes.finishedUnread("Offer A is cheapest.")
        assertTrue(note.startsWith(TaskStatusNotes.LABEL) && note.endsWith("only to read if the user asks for it: Offer A is cheapest."), note)
        assertTrue("(the rest is in the chat)" in TaskStatusNotes.finishedUnread("long ".repeat(400)))
    }
}
