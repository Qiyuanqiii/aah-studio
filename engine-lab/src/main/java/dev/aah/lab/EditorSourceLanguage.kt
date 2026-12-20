package dev.aah.lab

/** Scan only the supplied editor page. Offsets are UTF-16 offsets into that exact text. */
internal enum class EditorSourceLanguage {
    KOTLIN, JAVA;

    fun lineEnd(text: String, start: Int): Int {
        var i = start + 2
        while (i < text.length && text[i] != '\n' && text[i] != '\r') i++
        return i
    }

    fun blockEnd(text: String, start: Int): Int {
        var i = start + 2
        var depth = 1
        while (i < text.lastIndex) {
            when {
                text.startsWith("*/", i) -> { i += 2; if (--depth == 0) return i }
                this == KOTLIN && text.startsWith("/*", i) -> { i += 2; depth++ }
                else -> i++
            }
        }
        return text.length
    }

    private fun quoteWidth(text: String, i: Int): Int = if (text.startsWith("\"\"\"", i)) 3 else 1

    // Delimiters inside literals (including nested Kotlin interpolation and Java text blocks)
    // are not comment tokens. Keep an explicit stack only when a template actually needs it.
    fun literalEnd(text: String, start: Int): Int {
        var i = start
        var width = quoteWidth(text, i)
        var quote = text[i]
        var depth = 0
        data class Frame(val quote: Char, val width: Int, val depth: Int)
        var stack: ArrayDeque<Frame>? = null
        fun push() {
            val frames = stack ?: ArrayDeque<Frame>().also { stack = it }
            frames.addLast(Frame(quote, width, depth))
        }
        fun pop(): Boolean {
            val outer = stack?.removeLastOrNull() ?: return false
            quote = outer.quote; width = outer.width; depth = outer.depth
            return true
        }
        i += width
        while (i < text.length) {
            val c = text[i]
            if (depth > 0) {
                when {
                    text.startsWith("/*", i) -> i = blockEnd(text, i)
                    text.startsWith("//", i) -> i = lineEnd(text, i)
                    c == '"' || c == '\'' -> { push(); depth = 0; width = quoteWidth(text, i); quote = c; i += width }
                    c == '{' -> { depth++; i++ }
                    c == '}' -> { i++; if (--depth == 0) pop() }
                    else -> i++
                }
            } else when {
                c == '\\' && (width == 1 || this == JAVA) -> i += minOf(2, text.length - i)
                this == KOTLIN && quote == '"' && text.startsWith("\${", i) -> {
                    push(); depth = 1; i += 2
                }
                c == quote && (width == 1 || text.startsWith("\"\"\"", i)) -> {
                    i += width
                    // A Kotlin raw string can end with quote characters immediately before its closing delimiter.
                    if (this == KOTLIN && width == 3) while (i < text.length && text[i] == '"') i++
                    if (!pop()) return i
                }
                width == 1 && (c == '\r' || c == '\n') -> if (!pop()) return i
                else -> i++
            }
        }
        return i
    }
}
