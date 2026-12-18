package dev.hermeskotlin.core.voice

/**
 * What the person's words after they cut the voice off say about the rest of Hermes' answer it was reading out
 * ([ResponseTurns] holds those sentences meanwhile): go on with it, drop it, or wait while they ask something else.
 */
internal enum class Interruption {
    /** No words, or only a sound like "uh" or "okay": not a turn of their own, so the answer goes on once it's quiet. */
    Nothing,

    /** Mostly the voice's own last words, heard back through the microphone: the answer goes on too. */
    Echo,

    /** "Continue", "go on": the answer goes on, and it isn't a new request. */
    Resume,

    /** "Stop", "never mind": the rest of the answer is dropped. */
    Stop,

    /** Anything else (a question, a correction): what they said is answered first, and the rest waits. */
    Request,
}

/**
 * Judges [transcript], the person's whole utterance, after they cut the voice off; [voiceSaid] is what the voice said
 * last. Phrases match the whole utterance only, after lower-casing, dropping punctuation and a courtesy word or two
 * around them ("okay, continue please"): "continue with the flights" is a request.
 */
internal fun interruptionOf(transcript: String, voiceSaid: String): Interruption {
    val words = spokenWords(transcript)
    if (words.isEmpty()) return Interruption.Nothing
    val phrase = withoutCourtesy(words).joinToString(" ")
    if (phrase in STOP_WORDS || isVoiceStopCommand(transcript)) return Interruption.Stop
    if (phrase in RESUME_WORDS) return Interruption.Resume
    if (words.all { it in FILLER_WORDS } || words.size == 1 && words[0].length <= 2 && words[0] != "no") return Interruption.Nothing
    if (words.size >= ECHO_MIN_WORDS && echoes(words, spokenWords(withoutExpressionTags(voiceSaid)).takeLast(VOICE_WORDS))) return Interruption.Echo
    return Interruption.Request
}

/** Whether [words] are mostly [voice]'s, in its order: the share of them found in it in order (the longest such run). */
private fun echoes(words: List<String>, voice: List<String>): Boolean {
    if (voice.isEmpty()) return false
    // Longest common subsequence: an echo is transcribed imperfectly, a word lost or changed here and there.
    var previous = IntArray(voice.size + 1)
    for (word in words) {
        val row = IntArray(voice.size + 1)
        for (j in voice.indices) row[j + 1] = if (word == voice[j]) previous[j] + 1 else maxOf(previous[j + 1], row[j])
        previous = row
    }
    return previous[voice.size] >= ECHO_SHARE * words.size
}

// Before the phrase lists below, which are built with them.
private val APOSTROPHES = Regex("['\u2018\u2019\u02bc]")
private val NOT_A_WORD = Regex("[^\\p{L}\\p{N}]+")

/** Lower-case words, without punctuation; an apostrophe goes ("that's" is "thats"). */
internal fun spokenWords(text: String): List<String> =
    text.lowercase().replace(APOSTROPHES, "").split(NOT_A_WORD).filter { it.isNotEmpty() }

private fun withoutCourtesy(words: List<String>): List<String> {
    var from = 0
    var to = words.size
    while (from < to && words[from] in LEADING_WORDS) from++
    while (to > from && words[to - 1] in TRAILING_WORDS) to--
    return words.subList(from, to)
}

private fun phrases(vararg said: String) = said.map { spokenWords(it).joinToString(" ") }.toSet()

/** Asks the voice to go on with the answer it was reading out. */
private val RESUME_WORDS = phrases(
    "continue", "go on", "keep going", "carry on", "resume", "keep talking", "keep reading", "continue reading",
    "you can continue", "you can go on", "you can carry on",
)

/** Asks it to stop: the rest of the answer isn't said. [isVoiceStopCommand]'s phrases count too. */
private val STOP_WORDS = phrases(
    "stop", "stop it", "stop that", "stop talking", "stop reading", "never mind", "nevermind", "forget it",
    "forget about it", "skip it", "skip that", "that's enough", "enough", "be quiet", "quiet", "shut up", "cancel",
    "cancel that", "no stop", "no thanks",
)

/** A sound or a nod, not something to answer. */
private val FILLER_WORDS = phrases("uh", "um", "umm", "uhm", "er", "erm", "ah", "oh", "eh", "hm", "hmm", "mm", "mmm", "mhm", "huh", "aha", "yeah", "yep", "ok", "okay", "right", "alright")

/** Said around a resume or stop phrase without changing it. */
private val LEADING_WORDS = phrases("yes", "yeah", "yep", "ok", "okay", "sure", "alright", "sorry", "please", "hey", "hermes", "oh", "um", "uh", "so", "and", "just", "well")
private val TRAILING_WORDS = phrases("please", "then", "now", "hermes")

/** How many of the voice's last words an echo is looked for in. */
private const val VOICE_WORDS = 80

/** Fewer words than this are too few to tell an echo by. */
private const val ECHO_MIN_WORDS = 3

/** The share of an utterance's words, in order, that makes it the voice's own words heard back. */
private const val ECHO_SHARE = 0.7
