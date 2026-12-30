package dev.aah.lab

private const val MEMORY_ELLIPSIS = " […] "
private fun Char.keepForMemory() = !isISOControl() || this == '\n' || this == '\r' || this == '\t'

/** Keep the original head/tail of the *filtered* UTF-16 sequence without copying the omitted middle. */
internal fun memoryExcerpt(text: String, limit: Int): String {
    require(limit >= 0)
    if (text.length <= limit) {
        // Most short user and assistant messages need no cleaning or new allocation.
        val firstControl = text.indexOfFirst { !it.keepForMemory() }
        if (firstControl < 0) return text
        return buildString(text.length - 1) {
            append(text, 0, firstControl)
            for (index in firstControl + 1 until text.length) {
                val value = text[index]
                if (value.keepForMemory()) append(value)
            }
        }
    }
    val first = text.indexOfFirst { it.keepForMemory() }
    if (first < 0) return ""
    val result = StringBuilder(minOf(limit, text.length - first))
    for (index in first until text.length) {
        val char = text[index]
        if (!char.keepForMemory()) continue
        if (result.length < limit) {
            result.append(char)
            continue
        }
        // This is the first printable unit above the limit. We now know an excerpt
        // is necessary, even if excluded controls padded the source past the limit.
        val tail = limit / 4
        val head = limit - tail - MEMORY_ELLIPSIS.length
        require(head >= 0)
        result.setLength(head)
        while (result.isNotEmpty() && result.last().isHighSurrogate()) result.setLength(result.length - 1)
        result.append(MEMORY_ELLIPSIS)

        val suffix = CharArray(tail)
        var source = text.length
        var slot = tail
        while (slot > 0) {
            val value = text[--source]
            if (value.keepForMemory()) suffix[--slot] = value
        }
        while (slot < tail && suffix[slot].isLowSurrogate()) slot++
        result.append(suffix, slot, tail - slot)
        break
    }
    return result.toString()
}
