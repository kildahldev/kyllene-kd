package dev.hermeskotlin.core.voice

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * One voice of the ElevenLabs library, as the gateway lists it (`GET /api/audio/elevenlabs/voices`): its [id], the
 * [name] the library gives it ("George - Warm, Captivating Storyteller") and a few words about it ([detail]: its
 * labels, such as "male, british", or its category, "premade"), when there are any.
 */
data class ElevenLabsVoice(val id: String, val name: String, val detail: String? = null) {
    /** The name before its tagline: "George" of "George - Warm, Captivating Storyteller". */
    val shortName: String get() = name.substringBefore(" - ").trim().ifEmpty { name }

    /** The tagline after the name, when the library gives one. */
    val tagline: String? get() = name.substringAfter(" - ", "").trim().ifEmpty { null }
}

/** The library, or none: not [available] when the gateway has no ElevenLabs key or ElevenLabs refused it. */
data class ElevenLabsVoices(val available: Boolean, val voices: List<ElevenLabsVoice> = emptyList())

/**
 * Reads the voices route's answer, `{available, voices: [{voice_id, name, label}]}` (hermes_cli/web_routers/audio.py),
 * where `label` is "name (category)". Labels and a category sent as fields of their own are read too. A voice
 * without an ID is left out; one without a name goes by its ID.
 */
fun parseElevenLabsVoices(body: JsonObject): ElevenLabsVoices {
    val voices = (body["voices"] as? JsonArray).orEmpty().mapNotNull { item ->
        val voice = item as? JsonObject ?: return@mapNotNull null
        val id = voice.text("voice_id")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val name = voice.text("name")?.trim()?.takeIf { it.isNotEmpty() } ?: id
        ElevenLabsVoice(id, name, voiceDetail(voice, name))
    }.distinctBy { it.id }
    val available = (body["available"] as? JsonPrimitive)?.booleanOrNull ?: voices.isNotEmpty()
    return ElevenLabsVoices(available, if (available) voices else emptyList())
}

/** "male, british" from the voice's labels; else its category, its own or the one in "Name (category)". */
private fun voiceDetail(voice: JsonObject, name: String): String? {
    val labels = (voice["labels"] as? JsonObject)?.let { labels ->
        LABEL_ORDER.mapNotNull { labels.text(it)?.trim()?.replace('_', ' ')?.takeIf(String::isNotEmpty) }
    }.orEmpty()
    if (labels.isNotEmpty()) return labels.distinct().joinToString(", ")
    voice.text("category")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val label = voice.text("label")?.trim().orEmpty()
    return label.removePrefix(name).trim().takeIf { it.startsWith("(") && it.endsWith(")") }
        ?.removeSurrounding("(", ")")?.trim()?.ifEmpty { null }
}

private val LABEL_ORDER = listOf("gender", "accent", "age", "use_case", "use case")

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
