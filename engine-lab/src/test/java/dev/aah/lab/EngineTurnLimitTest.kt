package dev.aah.lab

import java.io.EOFException
import java.io.IOException
import java.nio.channels.ClosedChannelException
import java.nio.file.AccessDeniedException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class EngineTurnLimitTest {
    @Test fun engineDeadlineRaisesATurnLimitForEitherEngine() {
        for (kind in AgentEngineKind.entries) {
            val logs = mutableListOf<String>()
            val deadline = assertThrows(EngineTurnInterrupted::class.java) {
                runBlocking {
                    AgentEngine { awaitCancellation() }.runTurn(kind, aahTestTurn(log = logs::add), 10L)
                }
            }
            assertEquals("${kind.title} 回合超时", deadline.message)
            assertEquals(listOf(deadline.message), logs)
        }
    }

    @Test fun outerDeadlineAndToolTimeoutAreNotEngineLimits() {
        val turn = aahTestTurn(log = { fail("Unexpected turn timeout") })
        assertThrows(TimeoutCancellationException::class.java) {
            runBlocking {
                withTimeout(10L) {
                    AgentEngine { awaitCancellation() }.runTurn(AgentEngineKind.CODEX, turn)
                }
            }
        }
        assertThrows(TimeoutCancellationException::class.java) {
            runBlocking {
                AgentEngine { withTimeout(10L) { awaitCancellation() } }.runTurn(AgentEngineKind.KOTLIN, turn)
            }
        }
    }

    @Test fun codexServesACachedResultAtTheLimitButRejectsNewCallsAndConflictingReplays() {
        var dispatched = 0
        val result = JsonObject(emptyMap())
        val turn = aahTestTurn(mode = TaskMode.DOCUMENT) { _, _ -> dispatched++; result }
        val calls = EngineSession.CodexToolCalls(turn)
        fun call(id: String, name: String = "read_file", namespace: String? = null) = buildJsonObject {
            put("callId", id)
            put("tool", name)
            if (namespace != null) put("namespace", namespace)
            put("arguments", buildJsonObject { put("path", "src") })
        }
        runBlocking {
            repeat(turn.mode.toolCalls) { assertSame(result, calls.serve(call("id$it"))) }
            assertSame(result, calls.serve(call("id0")))
        }
        assertThrows(EngineTurnInterrupted::class.java) { runBlocking { calls.serve(call("two")) } }
        for (bad in listOf(call("id0", "write_file"), call("two", "disabled"), call("two", namespace = "forbidden"))) {
            val error = assertThrows(IOException::class.java) { runBlocking { calls.serve(bad) } }
            assertFalse(error is EngineTurnInterrupted)
        }
        assertEquals(turn.mode.toolCalls, dispatched)
    }

    @Test fun codexOnlyOffersResumeForALostConnectionAfterTheFirstTurnStarted() {
        for (phase in EngineSession.CodexPhase.entries) {
            val interruptions = listOf(
                phase.stdoutClosed(null),
                phase.stdinFailure(IOException(), processAlive = false),
                phase.stdinFailure(EOFException(), processAlive = true),
                phase.stdinFailure(ClosedChannelException(), processAlive = true),
                phase.rpcTimeout(if (phase == EngineSession.CodexPhase.STARTING) "turn/start" else "turn/steer"),
            )
            for (failure in interruptions) {
                assertEquals(failure.message, phase == EngineSession.CodexPhase.TURN_STARTED, failure is EngineTurnInterrupted)
            }
        }
    }

    @Test fun codexProtocolPermissionAndUnrelatedIoFailuresRemainTerminalDuringATurn() {
        val phase = EngineSession.CodexPhase.TURN_STARTED
        val failures = listOf(
            phase.stdoutClosed(IOException()),
            phase.stdoutClosed(IOException("Codex stdout 消息过大")),
            phase.stdoutClosed(IOException("Codex stdout 不是有效的 JSON-RPC 消息")),
            phase.stdoutClosed(IOException("private")),
            phase.stdinFailure(IOException("private"), processAlive = true),
            phase.stdinFailure(AccessDeniedException("private"), processAlive = false),
        )
        for (failure in failures) {
            assertFalse(failure is EngineTurnInterrupted)
            assertFalse("private" in failure.message.orEmpty())
        }
    }
}
