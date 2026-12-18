package dev.hermeskotlin.core.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/*
 * ElevenLabs Realtime, Desktop's `voice.voice_chat_mode: elevenlabs-live`: a speech-to-speech model on a WebSocket that
 * speaks the OpenAI Realtime events, 24 kHz PCM16 both ways. The gateway mints a short-lived token and builds the
 * `session.update` (persona and the `ask_hermes` / `steer_hermes` / `cancel_hermes` hand-off tools), so the
 * ElevenLabs key stays there. The model hands real work to Hermes by calling those tools.
 *
 * Desktop: apps/desktop/src/lib/realtime-socket-live.ts and realtime-socket-vendors.ts; gateway:
 * speech/voice/elevenlabs_live.py.
 */

/** The live engines Kyllene can run, by their `voice.voice_chat_mode` name. */
object LiveEngines {
    const val GPT_LIVE = "gpt-live"
    const val ELEVENLABS_LIVE = "elevenlabs-live"
}

/**
 * What the gateway hands over for one ElevenLabs call (`POST /api/audio/voice-live/session` with `engine`):
 * where to connect, the token that opens the socket, the `session.update` to send first, and the line the voice
 * greets with (blank when `voice.greeting` is off). The token is a secret: [toString] leaves it out.
 */
class RealtimeGrant(val token: String, val url: String, val sessionUpdate: JsonObject, val greeting: String) {
    /** The socket's subprotocols: the token rides in one, since a browser can't set upgrade headers. */
    val protocols: List<String> get() = listOf("realtime", "openai-insecure-api-key.$token")

    override fun toString() = "RealtimeGrant(url=$url)"
}

/** Reads the session answer; null when a field the call needs is missing. */
fun parseRealtimeGrant(body: JsonObject): RealtimeGrant? {
    val token = body.text("token")?.trim().orEmpty()
    val url = body.text("url")?.trim().orEmpty()
    val update = body["session_update"] as? JsonObject
    if (token.isEmpty() || !url.startsWith("wss://") && !url.startsWith("ws://") || update == null) return null
    return RealtimeGrant(token, url, update, body.text("greeting")?.trim().orEmpty())
}

/** A function call the model made, as the server reports it (an output item, or the arguments-done event). */
data class RealtimeFunctionCall(val callId: String, val name: String?, val arguments: String?, val status: String?)

/** The server events the call acts on. */
sealed interface RealtimeEvent {
    /** `session.updated`: the session the gateway built is in force. */
    data object Configured : RealtimeEvent

    data class Audio(val itemId: String, val contentIndex: Int, val base64: String) : RealtimeEvent

    data class AssistantTranscript(val itemId: String?, val responseId: String?, val delta: String) : RealtimeEvent

    data class UserTranscript(val itemId: String?, val text: String) : RealtimeEvent

    data object SpeechStarted : RealtimeEvent

    data object SpeechStopped : RealtimeEvent

    data class ResponseCreated(val responseId: String) : RealtimeEvent

    data class ResponseDone(val responseId: String, val status: String, val calls: List<RealtimeFunctionCall>) : RealtimeEvent

    data class ArgumentsDone(val call: RealtimeFunctionCall, val responseId: String) : RealtimeEvent

    data class ItemDone(val call: RealtimeFunctionCall) : RealtimeEvent

    data class Failure(val message: String, val code: String?) : RealtimeEvent
}

private val realtimeJson = Json { ignoreUnknownKeys = true }

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

private fun functionCall(item: JsonObject?): RealtimeFunctionCall? {
    if (item == null || item.text("type") != "function_call") return null
    val callId = item.text("call_id")?.takeIf { it.isNotEmpty() } ?: return null
    return RealtimeFunctionCall(callId, item.text("name"), item.arguments(), item.text("status"))
}

/** `arguments` is a JSON string on the wire; an object is taken too. */
private fun JsonObject.arguments(): String? = when (val raw = this["arguments"]) {
    is JsonObject -> raw.toString()
    is JsonPrimitive -> raw.contentOrNull
    else -> null
}

/** Reads one server event; null for the ones the call has no use for, or garbage. */
fun parseRealtimeEvent(raw: String): RealtimeEvent? {
    val event = runCatching { realtimeJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
    return when (event.text("type")) {
        "session.updated" -> RealtimeEvent.Configured
        // The GA names are what ElevenLabs sends; the beta ones as Desktop takes them too.
        "response.output_audio.delta", "response.audio.delta" -> {
            val audio = event.text("delta") ?: event.text("audio") ?: return null
            RealtimeEvent.Audio(event.text("item_id").orEmpty(), event.int("content_index") ?: 0, audio)
        }
        "response.output_audio_transcript.delta", "response.audio_transcript.delta" ->
            event.text("delta")?.let { RealtimeEvent.AssistantTranscript(event.text("item_id"), event.text("response_id"), it) }
        "conversation.item.input_audio_transcription.completed" ->
            // Interim results repeat the utterance; only the final one counts.
            if (event.text("status") == "in_progress") null
            else event.text("transcript")?.let { RealtimeEvent.UserTranscript(event.text("item_id"), it) }
        "input_audio_buffer.speech_started" -> RealtimeEvent.SpeechStarted
        "input_audio_buffer.speech_stopped" -> RealtimeEvent.SpeechStopped
        "response.created" -> RealtimeEvent.ResponseCreated((event["response"] as? JsonObject)?.text("id").orEmpty())
        "response.done" -> {
            val response = event["response"] as? JsonObject
            val output = (response?.get("output") as? JsonArray).orEmpty().mapNotNull { functionCall(it as? JsonObject) }
            RealtimeEvent.ResponseDone(response?.text("id").orEmpty(), response?.text("status").orEmpty(), output)
        }
        "response.function_call_arguments.done" -> {
            val callId = event.text("call_id")?.takeIf { it.isNotEmpty() } ?: return null
            RealtimeEvent.ArgumentsDone(RealtimeFunctionCall(callId, event.text("name"), event.arguments(), null), event.text("response_id").orEmpty())
        }
        "response.output_item.done" -> functionCall(event["item"] as? JsonObject)?.let(RealtimeEvent::ItemDone)
        "error" -> {
            val error = event["error"]
            val detail = error as? JsonObject
            val message = detail?.text("message") ?: (error as? JsonPrimitive)?.contentOrNull ?: event.text("message") ?: "ElevenLabs error"
            RealtimeEvent.Failure(message, detail?.text("code"))
        }
        else -> null
    }
}

/** The tool arguments as an object; `{}` for anything else. */
fun parseToolArguments(raw: String?): JsonObject =
    runCatching { realtimeJson.parseToJsonElement(raw ?: "{}") as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())

/** What a hand-off tool asks of Hermes. */
enum class HandOff { Ask, Steer, Cancel }

/** The shared hand-off tools the gateway's `session.update` declares (live_policy.py `LIVE_TOOLS`), by name. */
internal class HandOffTool(val action: HandOff, val argument: String?, val status: String)

internal val HAND_OFF_TOOLS = mapOf(
    "ask_hermes" to HandOffTool(HandOff.Ask, "request", "working"),
    "steer_hermes" to HandOffTool(HandOff.Steer, "message", "steered"),
    "cancel_hermes" to HandOffTool(HandOff.Cancel, null, "cancelled"),
)

/** Client events. */
object RealtimeCommands {
    fun append(base64: String) = buildJsonObject {
        put("type", "input_audio_buffer.append")
        put("audio", base64)
    }.toString()

    fun responseCreate() = buildJsonObject { put("type", "response.create") }.toString()

    /** Cancels the response running. */
    fun responseCancel() = buildJsonObject { put("type", "response.cancel") }.toString()

    /** The answer to a tool call: it returns at once, Hermes works in the background. */
    fun toolOutput(callId: String, output: JsonObject) = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "function_call_output")
            put("call_id", callId)
            put("output", output.toString())
        }
    }.toString()

    /**
     * A note for the model on the user channel, `<system>`-tagged: this model ignores a mid-call `system` item
     * (Desktop's `noteItem` for ElevenLabs).
     */
    fun note(text: String) = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "message")
            put("role", "user")
            putJsonArray("content") {
                addJsonObject {
                    put("type", "input_text")
                    put("text", systemTagged(text))
                }
            }
        }
    }.toString()

    /** What makes the voice say [text] as it is: no forced message on this wire, so it's asked to (`sayEvents`). */
    fun say(text: String) = listOf(note("Say this to the user now, word for word, then stop: $text"), responseCreate())

    /** Keeps in the model's context only what the user heard of an item they cut off. */
    fun truncate(itemId: String, contentIndex: Int, audioEndMs: Long) = buildJsonObject {
        put("type", "conversation.item.truncate")
        put("item_id", itemId)
        put("content_index", contentIndex)
        put("audio_end_ms", audioEndMs)
    }.toString()
}

/** Operator text on the user channel; a `<system>` tag inside it can't close the wrapper early. */
fun systemTagged(text: String) = "<system>" + text.replace(SYSTEM_TAG) { "<${it.groupValues[1]}system\u200b>" } + "</system>"

private val SYSTEM_TAG = Regex("<(/?)system>", RegexOption.IGNORE_CASE)

/** The voice's inline expression tags (`[cheerful]`, `[slow]`), which it doesn't say aloud and the captions don't show. */
fun withoutExpressionTags(text: String) = text.replace(EXPRESSION_TAG, "")

private val EXPRESSION_TAG = Regex("""\[[a-z ]+]\s?""")

/** The server's close: a normal end at its session cap, a normal close, or a lost link (`closeReason`). */
fun realtimeCloseReason(code: Int, elapsedMs: Long, sessionLimitMs: Long = ELEVENLABS_SESSION_LIMIT_MS): String = when {
    elapsedMs >= sessionLimitMs - 5_000 -> "session_limit"
    code == 1000 -> "closed"
    else -> "connection_lost"
}

/** `max_duration_seconds` the gateway sets (elevenlabs_live.py): the server closes with 1000 then. */
const val ELEVENLABS_SESSION_LIMIT_MS = 600_000L

/**
 * Which function calls may run: only those whose item finished `completed` (Desktop's `CompletedToolCalls`). A call
 * in a response the user interrupted ends `cancelled` or `incomplete` and starts no work. Each call id runs once.
 */
class CompletedToolCalls(private val run: (RealtimeFunctionCall) -> Unit) {
    private val pending = LinkedHashMap<String, Pair<RealtimeFunctionCall, String>>()
    private val settled = LinkedHashSet<String>()
    private val finished = LinkedHashMap<String, String>()

    fun argumentsDone(call: RealtimeFunctionCall, responseId: String) {
        if (call.callId in settled) return
        val status = responseId.takeIf { it.isNotEmpty() }?.let(finished::get)
        if (status != null) settle(call, status) else pending[call.callId] = call to responseId
    }

    fun itemDone(item: RealtimeFunctionCall) {
        if (item.callId in settled) return
        settle(merge(pending[item.callId]?.first, item), item.status.orEmpty())
    }

    fun responseDone(responseId: String, status: String, output: List<RealtimeFunctionCall>) {
        if (responseId.isNotEmpty()) {
            finished[responseId] = status
            if (finished.size > 64) finished.remove(finished.keys.first())
        }
        for (item in output) {
            if (item.callId !in settled) settle(merge(pending[item.callId]?.first, item), item.status ?: status)
        }
        for ((callId, entry) in pending.entries.toList()) {
            if (entry.second.isEmpty() || entry.second == responseId) {
                pending.remove(callId)
                settle(entry.first, status)
            }
        }
    }

    private fun merge(stashed: RealtimeFunctionCall?, item: RealtimeFunctionCall) =
        item.copy(name = item.name ?: stashed?.name, arguments = item.arguments ?: stashed?.arguments)

    private fun settle(call: RealtimeFunctionCall, status: String) {
        settled += call.callId
        if (settled.size > 256) settled.remove(settled.first())
        pending.remove(call.callId)
        if (status == "completed") run(call)
    }
}
