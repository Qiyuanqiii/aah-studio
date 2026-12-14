package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentEngineKindTest {
    @Test fun newTasksDefaultToCodexWithoutARecognizedPreference() {
        assertEquals(AgentEngineKind.CODEX, AgentEngineKind.fromPreference(null))
        assertEquals(AgentEngineKind.CODEX, AgentEngineKind.fromPreference("unknown"))
    }

    @Test fun storedNamesRemainIndependentOfDisplayTitles() {
        assertEquals(AgentEngineKind.KOTLIN, AgentEngineKind.fromPreference("KOTLIN"))
        assertEquals("AAH", AgentEngineKind.KOTLIN.title)
        assertEquals(AgentEngineKind.CODEX, AgentEngineKind.fromPreference("CODEX"))
        assertEquals("Codex", AgentEngineKind.CODEX.title)
    }
}
