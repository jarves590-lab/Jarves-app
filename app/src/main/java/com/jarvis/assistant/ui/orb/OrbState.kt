package com.jarvis.assistant.ui.orb

/**
 * Visual and session states driving the 3D Fibonacci orb.
 */
enum class OrbState {
    STANDBY,
    LISTENING,
    THINKING,
    SPEAKING;

    fun statusLabel(): String = name.lowercase()
}
