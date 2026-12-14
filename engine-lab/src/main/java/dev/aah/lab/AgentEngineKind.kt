package dev.aah.lab

enum class AgentEngineKind(val title: String) {
    CODEX("Codex"),
    KOTLIN("AAH");

    companion object {
        internal fun fromPreference(value: String?) = entries.firstOrNull { it.name == value } ?: CODEX
    }
}
