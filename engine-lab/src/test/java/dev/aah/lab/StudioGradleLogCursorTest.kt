package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StudioGradleLogCursorTest {
    private fun caller(host: SampleTools): suspend (JsonElement?) -> JsonObject {
        val dispatch = EngineSession.projectWorkflowDispatch(TaskMode.PROJECT, host, false, true, emptyList(),
            AgentToolGate { _, _, approve, action -> approve(); action() }, {}, { _, _, _ -> }, authorize = { _, _ -> })
        return { offset -> dispatch("gradle_job_log", buildJsonObject {
            put("job_id", "fixture")
            if (offset != null) put("offset", offset)
        }) }
    }

    @Test fun aWorkerCursorAboveTwoGiBIsAcceptedByTheSchemaAndReachedUnchanged(): Unit = runBlocking {
        val offsets = mutableListOf<Long>()
        val call = caller(object : SampleTools {
            override suspend fun gradleJobLog(id: String, offset: Int) = gradleJobLog(id, offset.toLong())
            override suspend fun gradleJobLog(id: String, offset: Long): String {
                offsets += offset
                return "byte_offset=$offset"
            }
        })
        for (n in listOf(0L, Int.MAX_VALUE.toLong(), Int.MAX_VALUE + 1L, Long.MAX_VALUE)) {
            assertEquals(JsonPrimitive(true), call(JsonPrimitive(n))["success"])
        }
        assertEquals(JsonPrimitive(true), call(null)["success"])
        assertEquals(listOf(0L, Int.MAX_VALUE.toLong(), Int.MAX_VALUE + 1L, Long.MAX_VALUE, 0L), offsets)
        for (bad in listOf(JsonPrimitive(-1), JsonPrimitive("2147483648"), JsonPrimitive(1.5),
            Json.parseToJsonElement("9223372036854775808"), JsonNull)) {
            assertEquals(JsonPrimitive(false), call(bad)["success"])
        }
        assertEquals(5, offsets.size)
    }

    @Test fun existingIntOnlyHostHandlesSmallPagesAndNeverWrapsWideOffsets(): Unit = runBlocking {
        val offsets = mutableListOf<Int>()
        val call = caller(object : SampleTools {
            override suspend fun gradleJobLog(id: String, offset: Int): String {
                offsets += offset
                return "ok"
            }
        })
        assertEquals(JsonPrimitive(true), call(JsonPrimitive(19))["success"])
        assertEquals(JsonPrimitive(false), call(JsonPrimitive(Int.MAX_VALUE + 1L))["success"])
        assertEquals(listOf(19), offsets)
    }
}
