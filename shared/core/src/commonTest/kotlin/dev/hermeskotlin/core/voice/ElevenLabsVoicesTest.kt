package dev.hermeskotlin.core.voice

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ElevenLabsVoicesTest {

    private val url = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private fun api(status: HttpStatusCode = HttpStatusCode.OK, body: String, seen: MutableList<String> = mutableListOf()) =
        AudioApi(createHttpClient(MockEngine { request ->
            seen += request.url.encodedPath + "?" + request.url.encodedQuery
            respond(body, status, json)
        }))

    @Test
    fun theLibraryComesWithEachVoicesIdNameAndCategory() = runTest {
        val seen = mutableListOf<String>()
        val result = api(body = """
            {"available": true, "voices": [
              {"voice_id": "JBFqnCBsd6RMkjVDRZzb", "name": "George - Warm, Captivating Storyteller", "label": "George - Warm, Captivating Storyteller (premade)"},
              {"voice_id": "EXAVITQu4vr4xnSDxMaL", "name": "Sarah", "label": "Sarah"}
            ]}
        """, seen = seen).elevenLabsVoices(url, "rin")

        val voices = assertIs<ApiResult.Success<ElevenLabsVoices>>(result).value
        assertTrue(voices.available)
        assertEquals(
            listOf(
                ElevenLabsVoice("JBFqnCBsd6RMkjVDRZzb", "George - Warm, Captivating Storyteller", "premade"),
                ElevenLabsVoice("EXAVITQu4vr4xnSDxMaL", "Sarah", null),
            ),
            voices.voices,
        )
        assertEquals(listOf("/api/audio/elevenlabs/voices?profile=rin"), seen)
        assertEquals("George", voices.voices[0].shortName)
        assertEquals("Warm, Captivating Storyteller", voices.voices[0].tagline)
    }

    @Test
    fun aGatewayWithoutAKeySaysNoneAreAvailable() = runTest {
        val result = api(body = """{"available": false, "voices": [], "error": "unauthorized"}""").elevenLabsVoices(url, null)
        assertEquals(ElevenLabsVoices(available = false), assertIs<ApiResult.Success<ElevenLabsVoices>>(result).value)
    }

    @Test
    fun elevenLabsFailingIsAnError() = runTest {
        val result = api(HttpStatusCode.BadGateway, """{"detail": "Could not load ElevenLabs voices"}""").elevenLabsVoices(url, null)
        assertIs<ApiResult.Unavailable>(result)
    }

    @Test
    fun anAnswerThatIsntAnObjectIsAnError() = runTest {
        assertIs<ApiResult.Failed>(api(body = """[1, 2]""").elevenLabsVoices(url, null))
    }

    @Test
    fun oddVoicesAreReadOrLeftOut() {
        val voices = parseElevenLabsVoices(Json.parseToJsonElement("""
            {"available": true, "voices": [
              "not a voice",
              {"name": "No ID"},
              {"voice_id": "  ", "name": "Blank ID"},
              {"voice_id": "id-1"},
              {"voice_id": "id-2", "name": "Liam", "labels": {"gender": "male", "accent": "american", "description": ""}, "category": "premade"},
              {"voice_id": "id-3", "name": "Lily", "category": "cloned", "label": "Lily (premade)"},
              {"voice_id": "id-1", "name": "Again"},
              {"voice_id": "id-4", "name": null, "label": 7}
            ]}
        """).jsonObject)
        assertEquals(
            listOf(
                ElevenLabsVoice("id-1", "id-1", null),
                ElevenLabsVoice("id-2", "Liam", "male, american"),
                ElevenLabsVoice("id-3", "Lily", "cloned"),
                ElevenLabsVoice("id-4", "id-4", null),
            ),
            voices.voices,
        )
    }

    @Test
    fun voicesWithoutTheAvailableFlagCountWhenThereAreAny() {
        assertTrue(parseElevenLabsVoices(Json.parseToJsonElement("""{"voices": [{"voice_id": "a", "name": "A"}]}""").jsonObject).available)
        assertFalse(parseElevenLabsVoices(Json.parseToJsonElement("""{}""").jsonObject).available)
        // Not available: whatever came along isn't offered.
        assertEquals(emptyList(), parseElevenLabsVoices(Json.parseToJsonElement("""{"available": false, "voices": [{"voice_id": "a"}]}""").jsonObject).voices)
    }
}
