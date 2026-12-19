package dev.aah.lab

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal data class GuiNode(
    val path: String,
    val type: String?,
    val bounds: String,
    val text: String?,
    val description: String?,
    val clickable: Boolean,
    val longClickable: Boolean = false,
    // Used for local validation only. Neither editable text nor these selectors leave the device.
    val inputLabels: Set<String> = emptySet(),
    val scrolls: Set<UiScroll> = emptySet(),
)

internal data class GuiFrame(val window: Int, val nodes: List<GuiNode>) {
    fun visibleText(): String = redactTaskText(nodes.asSequence().mapNotNull { it.text }
        .filter { it.isNotBlank() }.distinct().take(8).joinToString(" · ")).take(240).ifBlank { "无可读文字" }

    fun observation(token: String): String = buildJsonObject {
        put("snapshot", token)
        putJsonArray("nodes") {
            for (node in nodes) {
                if (node.text == null && node.description == null) continue
                add(buildJsonObject {
                    put("path", node.path)
                    node.text?.let { put("text", it) }
                    node.description?.let { put("description", it) }
                    put("clickable", node.clickable)
                })
            }
        }
    }.toString().also {
        check(it.length <= 12_000) { "界面文本过多，无法返回完整观察结果" }
    }

    fun target(step: UiStep): Int = when (step.action) {
        UiAction.TAP -> clickTarget(this, step.tap)
        UiAction.LONG_PRESS -> clickTarget(this, step.tap, longPress = true)
        UiAction.INPUT -> nodes.indices.filter { step.tap in nodes[it].inputLabels }
            .singleOrNull() ?: error("找不到唯一可见且可输入的目标")
        UiAction.SCROLL -> nodes.indices.filter {
            val node = nodes[it]
            step.scroll in node.scrolls && (step.tap.isEmpty() || node.text == step.tap || node.description == step.tap)
        }.singleOrNull() ?: error("找不到唯一可见的滚动容器")
    }

    fun clickTarget(fresh: GuiFrame, label: String, longPress: Boolean = false): Int {
        check(this == fresh) { "界面已变化，请重新观察" }
        val supports: (GuiNode) -> Boolean = if (longPress) GuiNode::longClickable else GuiNode::clickable
        val matches = nodes.indices.filter { nodes[it].text == label || nodes[it].description == label }
        matches.singleOrNull()?.let { index ->
            check(supports(nodes[index])) { if (longPress) "匹配的控件不可长按" else "匹配的控件不可点击" }
            return index
        }
        return checkNotNull(splitButton(matches.map(nodes::get), label, supports)) { "找不到唯一匹配的控件" }
    }

    private fun splitButton(matches: List<GuiNode>, label: String, supports: (GuiNode) -> Boolean): Int? {
        // Compose can expose a button's full-size description and its text as separate children.
        if (matches.size != 2 || matches.any(supports)) return null
        val description = matches.singleOrNull { it.description == label && it.text.isNullOrBlank() } ?: return null
        val text = matches.singleOrNull { it.text == label && it.description.isNullOrBlank() } ?: return null
        val parentPath = description.path.substringBeforeLast('.', "")
        if (parentPath.isEmpty() || text.path.substringBeforeLast('.', "") != parentPath) return null
        return nodes.indices.singleOrNull { index ->
            val parent = nodes[index]
            parent.path == parentPath && supports(parent) && parent.bounds == description.bounds &&
                parent.text.isNullOrBlank() && parent.description.isNullOrBlank()
        }
    }

    fun requireTextAbsent(expected: String) {
        require(nodes.none { it.text == expected }) { "预期文本在操作前已存在，无法用于核验变化" }
    }

    fun hasUniqueText(expected: String): Boolean {
        val count = nodes.count { it.text == expected }
        check(count <= 1) { "预期文本存在多处，无法核验" }
        return count == 1
    }

    fun verifyTransitionFrom(before: GuiFrame, expected: String) {
        check(window == before.window) { "目标窗口已变化" }
        before.requireTextAbsent(expected)
        check(hasUniqueText(expected)) { "任务未完成，目标窗口没有显示预期文字「$expected」" }
    }
}
