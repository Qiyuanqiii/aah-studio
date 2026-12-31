package dev.aah.lab

// Do not interpret shell / workflow expressions or triple braces as template fields.
private val placeholder = Regex("""(?<![\x24{])\{\{([^{}|\r\n]{1,40})(?:\|([^{}|\r\n]{1,128}))?\}\}(?!\})""")
private val validName = Regex("""[\p{L}\p{N}_][\p{L}\p{N}_ .-]*""")

internal data class StudioPromptSlot(val range: IntRange, val name: String, val initial: String)
internal data class StudioFilledPrompt(val text: String, val substitutions: List<IntRange>)

internal class StudioPromptTemplate(val source: String) {
    val slots = placeholder.findAll(source).mapNotNull { match ->
        val name = match.groupValues[1].trim()
        if (!validName.matches(name)) return@mapNotNull null
        StudioPromptSlot(match.range, name, match.groupValues[2].trim())
    }.toList()

    // Preserve the first appearance order. Repeated fields share the first non-empty default.
    val defaults = buildMap<String, String> {
        for (slot in slots) if (get(slot.name).isNullOrEmpty()) put(slot.name, slot.initial)
    }

    // Only scan the source. Pasted values may contain braces, dollar signs or backslashes.
    fun render(values: Map<String, String>): StudioFilledPrompt? {
        val result = StringBuilder()
        val ranges = mutableListOf<IntRange>()
        var start = 0
        for (slot in slots) {
            result.append(source, start, slot.range.first)
            val value = values.getValue(slot.name)
            val replacement = if (value.isBlank()) "{{" + slot.name + "}}" else value
            if (replacement.length > EngineSession.MAX_TASK_TEXT - result.length) return null
            val from = result.length
            result.append(replacement)
            ranges += from until result.length
            start = slot.range.last + 1
        }
        if (source.length - start > EngineSession.MAX_TASK_TEXT - result.length) return null
        result.append(source, start, source.length)
        return StudioFilledPrompt(result.toString(), ranges)
    }
}

internal fun studioPromptToken(name: String, initial: String): String? {
    val key = name.trim()
    val value = initial.trim()
    if (key.codePointCount(0, key.length) > 40 || !validName.matches(key)) return null
    if (value.codePointCount(0, value.length) > 128 || value.any { it in "{}|\r\n" }) return null
    return if (value.isEmpty()) "{{$key}}" else "{{$key|$value}}"
}
