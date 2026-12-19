package com.jarvis.assistant.data

/**
 * Core app-wide constants for wake phrases, Gemini Live model/endpoint, and voices.
 */
object JarvisConstants {
    val WAKE_PHRASES: List<String> = listOf("hey jarvis", "ok jarvis", "jarvis")

    const val GEMINI_MODEL = "models/gemini-3.1-flash-live-preview"
    val ALL_MODELS: List<String> = listOf(
        "models/gemini-3.1-flash-live-preview",
        "models/gemini-2.5-flash-native-audio-preview-12-2025",
        "models/gemini-2.5-flash-preview-native-audio-dialog",
        "models/gemini-2.0-flash-live-001"
    )
    const val GEMINI_WS_ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    const val DEFAULT_VOICE = "Kore"
    val FEMALE_VOICES: Set<String> = setOf("Kore", "Aoede", "Leda", "Zephyr")
    val ALL_VOICES: List<String> = listOf(
        "Aoede",
        "Charon",
        "Kore",
        "Fenrir",
        "Puck",
        "Leda",
        "Orus",
        "Zephyr"
    )
}
