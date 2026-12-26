package dev.aah.lab

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.*

internal data class StudioSavedPrompt(
    val id: String,
    val title: String,
    val category: String,
    val body: String,
    val starred: Boolean = false,
)

internal val starterPrompts = listOf(
    StudioSavedPrompt("overview", "分析当前工程", "开发",
        "请先阅读工程结构和入口文件，说明应用的用途、主要模块和运行方式。列出关键文件路径，暂时不要修改代码。", true),
    StudioSavedPrompt("build", "排查构建失败", "调试",
        "从最近一次构建日志中找出第一个导致失败的错误，指出相关文件和行号，给出最小修复方案和验证步骤。"),
    StudioSavedPrompt("layout", "检查手机和平板布局", "界面",
        "检查当前页面在手机竖屏、平板横屏和软键盘弹出时的布局。找出遮挡、文字截断和按钮难以点击的地方，逐项给出改进建议。"),
    StudioSavedPrompt("review", "提交前审查", "开发",
        "审查当前未提交的改动，按严重程度列出可能引入的错误和缺少的测试。附上文件路径、行号和复现步骤，不要自动提交。"),
)

internal fun List<StudioSavedPrompt>.matchingPrompts(query: String, category: String?, starsOnly: Boolean): List<StudioSavedPrompt> {
    val term = query.trim()
    return filter {
        (!starsOnly || it.starred) && (category == null || it.category == category) &&
            (it.title.contains(term, true) || it.category.contains(term, true) || it.body.contains(term, true))
    }.sortedByDescending { it.starred }
}

internal fun appendStudioPrompt(draft: String, body: String): String? {
    val separator = if (draft.isEmpty() || draft.endsWith('\n')) "" else "\n"
    return (draft + separator + body).takeIf { it.length <= EngineSession.MAX_TASK_TEXT }
}

internal fun encodeStudioPrompts(prompts: List<StudioSavedPrompt>) = buildJsonArray {
    for (prompt in prompts) addJsonObject {
        put("id", prompt.id)
        put("title", prompt.title)
        put("category", prompt.category)
        put("body", prompt.body)
        put("starred", prompt.starred)
    }
}.toString()

internal fun decodeStudioPrompts(raw: String): List<StudioSavedPrompt> {
    val ids = mutableSetOf<String>()
    return Json.parseToJsonElement(raw).jsonArray.map { entry ->
        val obj = entry.jsonObject
        fun field(key: String) = obj.getValue(key).jsonPrimitive.also { require(it.isString) }.content
        val id = field("id")
        require(id.isNotBlank() && ids.add(id))
        StudioSavedPrompt(id, field("title"), field("category"), field("body"), obj.getValue("starred").jsonPrimitive.boolean)
    }
}

// One library per installation. An intentionally empty library must stay empty on restart.
internal class StudioPromptStore(directory: File) {
    private val file = AtomicFile(File(directory, "studio-prompts.json"))

    fun load(): List<StudioSavedPrompt> = synchronized(lock) {
        if (!file.baseFile.exists()) starterPrompts else decodeStudioPrompts(file.readFully().decodeToString())
    }

    fun save(previous: List<StudioSavedPrompt>, updated: List<StudioSavedPrompt>) = synchronized(lock) {
        if (load() != previous) throw IOException("Prompt library changed")
        val bytes = encodeStudioPrompts(updated).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        }
        if (!file.readFully().contentEquals(bytes)) throw IOException("Prompt library write failed")
    }

    private companion object {
        val lock = Any()
    }
}
