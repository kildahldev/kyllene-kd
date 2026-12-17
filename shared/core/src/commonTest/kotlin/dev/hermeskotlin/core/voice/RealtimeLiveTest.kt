package dev.hermeskotlin.core.voice

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The ElevenLabs Realtime wire as the server sent it (shapes recorded from the live service, ids made up). */
class RealtimeLiveTest {

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun readsTheGrantAndKeepsTheTokenOutOfItsText() {
        val grant = assertNotNull(
            parseRealtimeGrant(
                json("""{"ok":true,"token":"secret-1","expires_at":1797544298,"url":"wss://api.elevenlabs.io/v1/convai/realtime","model":"eleven_realtime_v1_mini","voice":"brian","session_update":{"type":"session.update","session":{"type":"realtime"}},"greeting":"Hey, what can I do?","engine":"elevenlabs-live"}"""),
            ),
        )
        assertEquals(listOf("realtime", "openai-insecure-api-key.secret-1"), grant.protocols)
        assertEquals("session.update", grant.sessionUpdate["type"]!!.jsonPrimitive.content)
        assertEquals("Hey, what can I do?", grant.greeting)
        assertFalse("secret-1" in grant.toString())
        // Without the token, the address or the session there's no call.
        assertNull(parseRealtimeGrant(json("""{"token":"","url":"wss://x","session_update":{}}""")))
        assertNull(parseRealtimeGrant(json("""{"token":"t","url":"https://x","session_update":{}}""")))
        assertNull(parseRealtimeGrant(json("""{"token":"t","url":"wss://x"}""")))
        // greeting off: blank.
        assertEquals("", parseRealtimeGrant(json("""{"token":"t","url":"wss://x","session_update":{},"greeting":""}"""))!!.greeting)
    }

    @Test
    fun readsTheEventsTheCallActsOn() {
        assertEquals(RealtimeEvent.Configured, parseRealtimeEvent("""{"type":"session.updated","session":{}}"""))
        assertEquals(
            RealtimeEvent.Audio("item_1", 0, "AAAA"),
            parseRealtimeEvent("""{"type":"response.output_audio.delta","response_id":"resp_1","item_id":"item_1","output_index":0,"content_index":0,"delta":"AAAA","event_id":"evt_1"}"""),
        )
        assertEquals(
            RealtimeEvent.AssistantTranscript("item_1", "resp_1", "The "),
            parseRealtimeEvent("""{"type":"response.output_audio_transcript.delta","response_id":"resp_1","item_id":"item_1","delta":"The "}"""),
        )
        // ElevenLabs sends the final transcript only, without a status.
        assertEquals(
            RealtimeEvent.UserTranscript("msg_000002", "The weather is lovely."),
            parseRealtimeEvent("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"msg_000002","content_index":0,"transcript":"The weather is lovely."}"""),
        )
        assertEquals(RealtimeEvent.SpeechStarted, parseRealtimeEvent("""{"type":"input_audio_buffer.speech_started","audio_start_ms":210,"item_id":"msg_2"}"""))
        assertEquals(RealtimeEvent.SpeechStopped, parseRealtimeEvent("""{"type":"input_audio_buffer.speech_stopped","audio_end_ms":3270,"item_id":"msg_2"}"""))
        assertEquals(RealtimeEvent.ResponseCreated("resp_1"), parseRealtimeEvent("""{"type":"response.created","response":{"id":"resp_1","status":"in_progress"}}"""))
        val cancelled = assertIs<RealtimeEvent.ResponseDone>(
            parseRealtimeEvent("""{"type":"response.done","response":{"id":"resp_2","status":"cancelled","status_details":{"type":"cancelled","reason":"turn_detected"},"output":[{"id":"item_2","type":"message","status":"incomplete"}]}}"""),
        )
        assertEquals("cancelled", cancelled.status)
        assertTrue(cancelled.calls.isEmpty())
        val error = assertIs<RealtimeEvent.Failure>(
            parseRealtimeEvent("""{"type":"error","error":{"type":"invalid_request_error","code":"conversation_already_has_active_response","message":"Conversation already has an active response.","param":null,"event_id":null}}"""),
        )
        assertEquals("conversation_already_has_active_response", error.code)
        assertEquals("Conversation already has an active response.", error.message)
    }

    @Test
    fun readsAFunctionCallWhereverTheServerReportsIt() {
        val args = """{\"request\": \"What is on my calendar tomorrow?\"}"""
        val done = assertIs<RealtimeEvent.ArgumentsDone>(
            parseRealtimeEvent("""{"type":"response.function_call_arguments.done","response_id":"resp_3","item_id":"item_3","output_index":0,"call_id":"chatcmpl-tool-a2a3","name":"ask_hermes","arguments":"$args"}"""),
        )
        assertEquals(RealtimeFunctionCall("chatcmpl-tool-a2a3", "ask_hermes", """{"request": "What is on my calendar tomorrow?"}""", null), done.call)
        assertEquals("resp_3", done.responseId)
        val item = assertIs<RealtimeEvent.ItemDone>(
            parseRealtimeEvent("""{"type":"response.output_item.done","item":{"id":"item_3","type":"function_call","status":"completed","name":"ask_hermes","call_id":"chatcmpl-tool-a2a3","arguments":"$args"}}"""),
        )
        assertEquals("completed", item.call.status)
        // A message item isn't a call.
        assertNull(parseRealtimeEvent("""{"type":"response.output_item.done","item":{"id":"item_1","type":"message","status":"completed"}}"""))
        assertEquals("What is on my calendar tomorrow?", parseToolArguments(item.call.arguments)["request"]!!.jsonPrimitive.content)
        assertTrue(parseToolArguments("not json").isEmpty())
    }

    @Test
    fun ignoresNoiseAndUnknownEvents() {
        assertNull(parseRealtimeEvent("""{"type":"output_audio_buffer.cleared","response_id":"resp_1"}"""))
        assertNull(parseRealtimeEvent("""{"type":"rate_limits.updated","rate_limits":[]}"""))
        assertNull(parseRealtimeEvent("not json"))
        assertNull(parseRealtimeEvent("""{"type":"response.function_call_arguments.done","name":"ask_hermes"}"""))
    }

    @Test
    fun onlyACompletedCallRunsAndOnlyOnce() {
        val ran = mutableListOf<RealtimeFunctionCall>()
        val calls = CompletedToolCalls { ran += it }
        val ask = RealtimeFunctionCall("c1", "ask_hermes", """{"request":"x"}""", null)
        calls.argumentsDone(ask, "r1")
        assertTrue(ran.isEmpty())
        calls.itemDone(ask.copy(status = "completed", arguments = null))
        assertEquals(listOf(ask.copy(status = "completed")), ran)
        // The response's own report of it doesn't run it again.
        calls.responseDone("r1", "completed", listOf(ask.copy(status = "completed")))
        assertEquals(1, ran.size)

        // A call in a response the user talked over starts no work.
        calls.argumentsDone(RealtimeFunctionCall("c2", "ask_hermes", "{}", null), "r2")
        calls.responseDone("r2", "cancelled", emptyList())
        assertEquals(1, ran.size)

        // Known only from its arguments, it settles with its response.
        calls.argumentsDone(RealtimeFunctionCall("c3", "cancel_hermes", "{}", null), "r3")
        calls.responseDone("r3", "completed", emptyList())
        assertEquals("c3", ran.last().callId)
    }

    @Test
    fun clientEventsHaveTheShapesTheServerTakes() {
        val output = json(RealtimeCommands.toolOutput("c1", json("""{"status":"working"}""")))
        assertEquals("conversation.item.create", output["type"]!!.jsonPrimitive.content)
        val item = output["item"]!!.jsonObject
        assertEquals("function_call_output", item["type"]!!.jsonPrimitive.content)
        assertEquals("""{"status":"working"}""", item["output"]!!.jsonPrimitive.content)

        val (say, create) = RealtimeCommands.say("It's sunny.").map(::json)
        val text = say["item"]!!.jsonObject["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertEquals("<system>Say this to the user now, word for word, then stop: It's sunny.</system>", text)
        assertEquals("user", say["item"]!!.jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("response.create", create["type"]!!.jsonPrimitive.content)

        // Text that tries to close the tag doesn't.
        assertEquals("<system>a </system\u200b> b</system>", systemTagged("a </system> b"))
        assertEquals("""{"type":"input_audio_buffer.append","audio":""}""", RealtimeCommands.append(""))
        val truncate = json(RealtimeCommands.truncate("item_1", 0, 1000))
        assertEquals(1000, truncate["audio_end_ms"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun theCloseAtTheSessionCapIsANormalEnd() {
        assertEquals("session_limit", realtimeCloseReason(1000, 600_000 + 2_000))
        assertEquals("closed", realtimeCloseReason(1000, 30_000))
        assertEquals("connection_lost", realtimeCloseReason(1006, 30_000))
    }

    @Test
    fun captionsLeaveOutTheVoicesExpressionTagsEvenSplitOverDeltas() {
        val filter = ExpressionTagFilter()
        assertEquals("", filter.take("i1", "[chee"))
        assertEquals("I agree. ", filter.take("i1", "rful] I agree. "))
        // A bracket held back that turns out not to be a tag is shown after all.
        val other = ExpressionTagFilter()
        assertEquals("Pick ", other.take("i2", "Pick [1"))
        assertEquals("[1] now", other.take("i2", "] now"))
        assertEquals("Hi there", withoutExpressionTags("[smile] Hi there"))
    }

    @Test
    fun anOlderGatewayKnowsOnlyGptLive() {
        val json = Json { ignoreUnknownKeys = true }
        val old = json.decodeFromString<VoiceLiveStatus>("""{"ok":true,"mode":"gpt-live","available":true,"reason":null,"model":"m","voice":"marin"}""")
        assertEquals(LiveEngines.GPT_LIVE, old.engine)
        assertTrue(old.live)
        assertNull(json.decodeFromString<VoiceLiveStatus>("""{"mode":"gpt-live","available":false}""").engine)
        assertNull(json.decodeFromString<VoiceLiveStatus>("""{"mode":"chained","available":true}""").engine)
    }

    @Test
    fun aNewerGatewayNamesTheEngineAndItsReadiness() {
        val json = Json { ignoreUnknownKeys = true }
        val status = json.decodeFromString<VoiceLiveStatus>(
            """{"ok":true,"selected":"elevenlabs-live","mode":"elevenlabs-live","available":true,"reason":null,"source":"ElevenLabs API key","auth":"api_key","credentials":{"subscription":false,"api_key":true},"model":"eleven_realtime_v1_mini","voice":"brian","greeting":true,
               "engines":{"gpt-live":{"available":false,"reason":"no key","model":"","voice":""},"elevenlabs-live":{"available":true,"reason":null,"source":"ElevenLabs API key","model":"eleven_realtime_v1_mini","voice":"brian"}}}""",
        )
        assertEquals(LiveEngines.ELEVENLABS_LIVE, status.engine)
        // The watch's calls stay GPT-Live's.
        assertFalse(status.live)
        // An engine Herald can't run, or one without its key: the chained chat.
        assertNull(json.decodeFromString<VoiceLiveStatus>("""{"mode":"grok-live","available":true,"engines":{"grok-live":{"available":true}}}""").engine)
        assertNull(json.decodeFromString<VoiceLiveStatus>("""{"mode":"elevenlabs-live","available":true,"engines":{"elevenlabs-live":{"available":false}}}""").engine)
    }
}
