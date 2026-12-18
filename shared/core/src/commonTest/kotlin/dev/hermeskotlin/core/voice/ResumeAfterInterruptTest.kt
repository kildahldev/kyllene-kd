package dev.hermeskotlin.core.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Hermes' answer the person cut in on: held, then said on or dropped by what they said ([ResponseTurns]). */
class ResumeAfterInterruptTest {

    /** [ResponseTurns] on a clock the test moves; what it had the voice say and the responses it asked for or cancelled. */
    private class Turns {
        var now = 0L
        private class Timer(val at: Long, val run: () -> Unit) {
            var cancelled = false
        }
        private val timers = ArrayList<Timer>()
        val said = ArrayList<String>()
        var creates = 0
        var cancels = 0
        val turns = ResponseTurns(
            say = { said += it },
            create = { creates++ },
            schedule = { delay, action ->
                val timer = Timer(now + delay, action)
                timers += timer
                ({ timer.cancelled = true })
            },
            cancel = { cancels++ },
        )
        private var nextResponse = 0

        fun advance(ms: Long) {
            val until = now + ms
            while (true) {
                val due = timers.filter { !it.cancelled && it.at <= until }.minByOrNull { it.at } ?: break
                timers.remove(due)
                now = due.at
                due.run()
            }
            now = until
        }

        /** The server starts the response asked for, or its own; returns its id. */
        fun created(): String = "r${++nextResponse}".also(turns::responseCreated)

        fun done(id: String, status: String = "completed") = turns.responseDone(id, status)

        /** The line asked for runs and ends in full. */
        fun sayInFull(): String {
            val id = created()
            done(id)
            return id
        }
    }

    private fun Turns.answer(vararg lines: String) = lines.forEach { turns.speak(it, relayed = true, turn = "d1") }

    /** "A." is being said (heard in part), "B." and "C." wait behind it, when the person cuts in. */
    private fun Turns.cutInOnFirstOfThree(): String {
        answer("A.", "B.", "C.")
        assertEquals(listOf("A."), said)
        val a = created()
        turns.userSpeechStarted { if (it == a) ResponseTurns.Heard.Part else null }
        // The server cancels its response itself.
        done(a, "cancelled")
        assertTrue(turns.holding())
        return a
    }

    @Test
    fun aSoundWithNoWordsResumesFromTheCutSentenceOnceItIsQuiet() {
        val t = Turns()
        t.cutInOnFirstOfThree()
        t.turns.userSpeechStopped()
        // Still waiting for words that might come.
        t.advance(2_000)
        assertEquals(listOf("A."), t.said)
        t.advance(1_000)
        // The cut sentence again, from its start, then the rest, one response each.
        assertEquals(listOf("A.", "A."), t.said)
        t.sayInFull()
        assertEquals(listOf("A.", "A.", "B."), t.said)
        t.sayInFull()
        t.sayInFull()
        assertEquals(listOf("A.", "A.", "B.", "C."), t.said)
        assertFalse(t.turns.holding())
    }

    @Test
    fun anEchoOfTheVoiceResumesAndItsReplyToItIsCancelled() {
        val t = Turns()
        t.turns.assistantTranscript("[calm] The table is booked for seven at Roma on Friday. ")
        t.cutInOnFirstOfThree()
        t.turns.userSpeechStopped()
        assertEquals(Interruption.Echo, t.turns.userSaid("The table is booked for seven at Roma."))
        // The server answers what it heard on its own: cancelled, not played.
        val auto = t.created()
        assertEquals(1, t.cancels)
        assertTrue(t.turns.suppressing())
        t.done(auto, "cancelled")
        assertEquals(listOf("A.", "A."), t.said)
    }

    @Test
    fun continueResumesAndTheServersReplyToItIsCancelled() {
        val t = Turns()
        t.cutInOnFirstOfThree()
        t.turns.userSpeechStopped()
        assertEquals(Interruption.Resume, t.turns.userSaid("Yes, continue please."))
        assertTrue(t.turns.continuing())
        val auto = t.created()
        assertEquals(1, t.cancels)
        assertEquals(listOf("A."), t.said)
        t.done(auto, "cancelled")
        assertEquals(listOf("A.", "A."), t.said)
        // Only the server's own replies are cancelled, not the lines said again.
        t.sayInFull()
        t.sayInFull()
        t.sayInFull()
        assertEquals(1, t.cancels)
        assertEquals(listOf("A.", "A.", "B.", "C."), t.said)
        // Not for long: later replies of the server's play.
        t.advance(10_000)
        assertFalse(t.turns.continuing())
    }

    @Test
    fun continueHeardAfterTheServersReplyStartedCutsThatReplyToo() {
        val t = Turns()
        t.cutInOnFirstOfThree()
        t.turns.userSpeechStopped()
        val auto = t.created()
        assertEquals(Interruption.Resume, t.turns.userSaid("Keep going."))
        assertEquals(1, t.cancels)
        assertTrue(t.turns.suppressing(auto))
        t.done(auto, "cancelled")
        assertEquals(listOf("A.", "A."), t.said)
    }

    @Test
    fun aRealRequestIsAnsweredFirstAndAHandOffDropsTheRest() {
        val t = Turns()
        t.cutInOnFirstOfThree()
        t.turns.userSpeechStopped()
        assertEquals(Interruption.Request, t.turns.userSaid("What about Saturday instead?"))
        val reply = t.created()
        t.done(reply)
        t.advance(5_000)
        // The rest waits: no line said over or after the server's answer to the question.
        assertEquals(listOf("A."), t.said)
        assertEquals(0, t.cancels)
        // Hermes' answer still streaming in waits with it.
        t.answer("D.")
        // ask_hermes: a new request. Its answer is said; nothing of the old one is.
        t.turns.dropRelayed()
        assertFalse(t.turns.holding())
        t.turns.speak("New.", relayed = true, turn = "d2")
        t.sayInFull()
        t.advance(70_000)
        assertEquals(listOf("A.", "New."), t.said)
    }

    @Test
    fun afterARealRequestContinueStillBringsTheRestBack() {
        val t = Turns()
        t.cutInOnFirstOfThree()
        t.turns.userSpeechStopped()
        t.turns.userSaid("Hang on, is that the Italian place?")
        t.done(t.created())
        t.advance(3_000)
        t.answer("D.")
        t.turns.userSpeechStarted()
        t.turns.userSpeechStopped()
        assertEquals(Interruption.Resume, t.turns.userSaid("Okay, go on."))
        t.done(t.created(), "cancelled")
        repeat(4) { t.sayInFull() }
        assertEquals(listOf("A.", "A.", "B.", "C.", "D."), t.said)
    }

    @Test
    fun stopDropsTheRestAndWhatStreamsInAfter() {
        val t = Turns()
        t.cutInOnFirstOfThree()
        t.turns.userSpeechStopped()
        assertEquals(Interruption.Stop, t.turns.userSaid("Never mind."))
        assertFalse(t.turns.holding())
        t.done(t.created())
        t.answer("D.")
        t.advance(5_000)
        assertEquals(listOf("A."), t.said)
    }

    @Test
    fun theRestExpiresAfterAMinute() {
        val t = Turns()
        t.cutInOnFirstOfThree()
        t.turns.userSpeechStopped()
        t.turns.userSaid("Who is the reservation under?")
        t.done(t.created())
        t.advance(59_000)
        assertTrue(t.turns.holding())
        t.advance(1_000)
        assertFalse(t.turns.holding())
        // Too late now; nor is the rest of that answer said alone, mid-way.
        t.answer("D.")
        t.turns.userSpeechStarted()
        t.turns.userSpeechStopped()
        assertEquals(null, t.turns.userSaid("Continue."))
        t.advance(5_000)
        assertEquals(listOf("A."), t.said)
        // A new request's answer is said.
        t.turns.dropRelayed()
        t.turns.speak("New.", relayed = true, turn = "d2")
        assertEquals(listOf("A.", "New."), t.said)
    }

    @Test
    fun aSentenceHeardInFullIsNotSaidAgain() {
        val t = Turns()
        t.answer("A.", "B.")
        val a = t.created()
        t.done(a)
        // "B." asked for and started, but none of it played yet; "A." was heard to its end.
        val b = t.created()
        t.turns.userSpeechStarted { if (it == a) ResponseTurns.Heard.Whole else ResponseTurns.Heard.None }
        t.done(b, "cancelled")
        t.turns.userSpeechStopped()
        t.advance(3_000)
        t.sayInFull()
        assertEquals(listOf("A.", "B.", "B."), t.said)
        assertFalse(t.turns.holding())
    }

    @Test
    fun aSentenceStillPlayingAfterItsResponseEndedIsSaidAgainFromItsStart() {
        val t = Turns()
        t.answer("A.", "B.")
        val a = t.created()
        t.done(a)
        // "B." was asked for; the server hasn't started it, and "A." is still coming out of the speaker.
        t.turns.userSpeechStarted { if (it == a) ResponseTurns.Heard.Part else null }
        t.turns.userSpeechStopped()
        // The ask for "B." is refused (the server is busy with the user's turn) and lapses; then "A." again, from its start.
        t.advance(3_000)
        repeat(3) { t.sayInFull() }
        assertEquals(listOf("A.", "B.", "A.", "B."), t.said)
    }

    @Test
    fun neverResumesOverThePersonTalking() {
        val t = Turns()
        t.cutInOnFirstOfThree()
        t.turns.userSpeechStopped()
        t.advance(2_000)
        t.turns.userSpeechStarted()
        t.advance(30_000)
        assertEquals(listOf("A."), t.said)
        t.turns.userSpeechStopped()
        t.advance(3_000)
        assertEquals(listOf("A.", "A."), t.said)
    }

    @Test
    fun cancelDropsTheRestForGood() {
        val t = Turns()
        t.cutInOnFirstOfThree()
        t.turns.userSpeechStopped()
        t.turns.userSaid("Actually cancel the booking search.")
        // cancel_hermes: RealtimeLiveSession drops what's relayed.
        t.turns.dropRelayed()
        t.done(t.created())
        t.turns.userSpeechStarted()
        t.turns.userSpeechStopped()
        assertEquals(null, t.turns.userSaid("Continue."))
        t.advance(70_000)
        assertEquals(listOf("A."), t.said)
    }

    @Test
    fun theVoicesOwnLinesAreNotHeld() {
        val t = Turns()
        t.turns.speak("Hey, what can I do?")
        val greeting = t.created()
        t.turns.userSpeechStarted { ResponseTurns.Heard.Part }
        t.done(greeting, "cancelled")
        assertFalse(t.turns.holding())
    }

    @Test
    fun interruptionsAreJudgedByTheWholeUtterance() {
        val voice = "Your flight to Rome leaves at nine fifteen from gate twelve."
        for (said in listOf("", "  ", "Uh.", "Hmm", "okay", "Mm-hmm.")) assertEquals(Interruption.Nothing, interruptionOf(said, voice), said)
        for (said in listOf("Continue.", "go on", "Keep going!", "carry on please", "Yes, continue.", "OK, go on then", "Hermes, continue")) {
            assertEquals(Interruption.Resume, interruptionOf(said, voice), said)
        }
        for (said in listOf("Stop.", "Never mind", "No, stop.", "Forget it.", "stop talking", "That's enough")) {
            assertEquals(Interruption.Stop, interruptionOf(said, voice), said)
        }
        for (said in listOf("Leaves at nine fifteen from gate twelve.", "your flight to rome leaves at nine")) {
            assertEquals(Interruption.Echo, interruptionOf(said, voice), said)
        }
        for (said in listOf("Continue with the hotels.", "Go on to Saturday's weather.", "What gate?", "No.", "Stop the container.", "Is the flight to Rome on time?")) {
            assertEquals(Interruption.Request, interruptionOf(said, voice), said)
        }
    }
}