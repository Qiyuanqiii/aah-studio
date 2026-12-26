package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test

class AahMultiAnswerTest {
    @Test fun retainsAllFinalTextInOrderWithoutIncludingCommentaryOrStartingAnotherRequest() = runBlocking {
        fun message(text: String, phase: String? = null) = buildJsonObject {
            put("type", "message")
            put("role", "assistant")
            phase?.let { put("phase", it) }
            put("content", buildJsonArray {
                add(buildJsonObject { put("type", "output_text"); put("text", text) })
            })
        }
        val turn = AgentTurn("fixture", TaskMode.CODE, "instructions", "Report build and tests",
            emptyList(), emptyList(), null, { _, _ -> false }, { _, _ -> error("Unexpected tool") })
        var requests = 0
        val result = AahEngine {
            requests++
            JsonArray(listOf(message("正在检查", "commentary"), message("构建成功。\n"),
                message("仍在汇总", "partial_answer"), message("24 项测试通过。", "final_answer"),
                message("", "final_answer")))
        }.run(turn)
        assertEquals(RunResult("completed", "构建成功。\n24 项测试通过。"), result)
        assertEquals(1, requests)
    }
}
