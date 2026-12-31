package dev.aah.lab

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString

private val languageAliases = mapOf(
    "kotlin" to "Kotlin", "kt" to "Kotlin", "kts" to "Kotlin", "java" to "Java",
    "gradle" to "Gradle", "build.gradle" to "Gradle", "settings.gradle" to "Gradle",
    "gradle.kts" to "Gradle Kotlin DSL", "build.gradle.kts" to "Gradle Kotlin DSL",
    "settings.gradle.kts" to "Gradle Kotlin DSL", "gradle-kotlin-dsl" to "Gradle Kotlin DSL",
    "gradle-kts" to "Gradle Kotlin DSL", "groovy" to "Groovy",
    "toml" to "TOML", "libs.versions.toml" to "TOML",
    "properties" to "Properties", "gradle.properties" to "Properties",
    "proguard" to "ProGuard", "proguard-rules.pro" to "ProGuard",
    "py" to "Python", "python" to "Python", "python3" to "Python",
    "js" to "JavaScript", "jsx" to "JSX", "javascript" to "JavaScript",
    "ts" to "TypeScript", "tsx" to "TSX", "typescript" to "TypeScript",
    "sh" to "Shell", "shell" to "Shell", "bash" to "Bash", "zsh" to "Zsh",
    "json" to "JSON", "sql" to "SQL", "xml" to "XML", "html" to "HTML", "svg" to "SVG",
    "css" to "CSS", "yaml" to "YAML", "yml" to "YAML", "dart" to "Dart",
    "c" to "C", "cpp" to "C++", "c++" to "C++", "csharp" to "C#", "cs" to "C#",
    "go" to "Go", "rs" to "Rust", "rust" to "Rust", "swift" to "Swift",
    "md" to "Markdown", "markdown" to "Markdown", "text" to "纯文本", "plaintext" to "纯文本",
)

private val safeLabel = Regex("""[a-zA-Z0-9+#._-]{1,24}""")
private val kotlinStart = Regex("""(?m)^\s*(?:(?:private|public|internal|suspend|override)\s+)*(?:fun |val |data class |@Composable\b)""")

internal fun ReplyBlock.codeLanguage(): String {
    val tag = language.lowercase().removePrefix("language-")
    languageAliases[tag]?.let { return it }
    if (safeLabel.matches(tag)) return tag
    // Avoid guessing from an entire large or still-streaming response.
    val sample = codeText.take(1024).trimStart()
    return when {
        sample.startsWith("#!") && sample.substringBefore('\n').contains("python") -> "Python"
        sample.startsWith("#!") && sample.substringBefore('\n').contains("sh") -> "Shell"
        sample.startsWith("<svg") -> "SVG"
        sample.startsWith("<!doctype html", true) || sample.startsWith("<html", true) -> "HTML"
        sample.startsWith("<?xml") || sample.startsWith("<manifest") -> "XML"
        sample.startsWith("{") && sample.drop(1).trimStart().startsWith('"') -> "JSON"
        sample.startsWith("def ") || sample.startsWith("from ") && " import " in sample -> "Python"
        sample.startsWith("SELECT ", true) && sample.contains(" FROM ", true) -> "SQL"
        sample.startsWith("public class ") || "public static void " in sample -> "Java"
        kotlinStart.containsMatchIn(sample) -> "Kotlin"
        sample.startsWith("function ") || sample.startsWith("const ") -> "JavaScript"
        else -> "代码"
    }
}

private const val literals = """"(?:\\.|[^"\\\n])*+"|'(?:\\.|[^'\\\n])*+'|\b\d+\b"""
private val proGuard = Regex("""#[^\n]*|$literals|\b(?:true|false)\b""")
private val script = Regex("""#[^\n]*|$literals|\b(?:import|from|as|def|class|return|if|elif|else|for|in|while|try|except|finally|raise|with|lambda|yield|and|or|not|is|True|False|None|async|await|pass|print|echo|export|then|fi|do|done|case|esac|local|function)\b""")
private val web = Regex("""//[^\n]*|/\*[\s\S]*?\*/|`[^`\n]*`|$literals|\b(?:import|export|default|from|as|type|interface|class|extends|function|const|let|var|return|if|else|for|of|in|while|try|catch|throw|new|this|async|await|true|false|null|undefined|string|number|boolean)\b""")
private val sql = Regex("""--[^\n]*|$literals|\b(?:select|from|where|and|or|join|on|as|group|order|by|limit|insert|into|values|update|set|delete|create|table|drop|not|null|distinct|desc|asc|count)\b""", RegexOption.IGNORE_CASE)

internal fun replyCodeText(
    text: String, language: String, keyword: Color, string: Color, comment: Color,
): AnnotatedString = when (language) {
    // Properties values can contain literal URLs and fragments, including both // and #.
    // A TOML page can start inside a multiline string; do not guess at quote or # boundaries.
    "纯文本", "Markdown", "Properties", "TOML" -> AnnotatedString(text)
    "Kotlin", "Gradle Kotlin DSL" -> highlightedCode(text, keyword, string, comment, source = EditorSourceLanguage.KOTLIN)
    "Java", "Gradle", "Groovy" -> highlightedCode(text, keyword, string, comment, source = EditorSourceLanguage.JAVA)
    "ProGuard" -> highlightedCode(text, keyword, string, comment, tokens = proGuard)
    "XML", "HTML", "SVG" -> highlightedCode(text, keyword, string, comment, markup = true)
    "Shell", "Bash", "Zsh", "Python", "YAML" -> highlightedCode(text, keyword, string, comment, tokens = script)
    "JavaScript", "TypeScript", "JSX", "TSX", "JSON" -> highlightedCode(text, keyword, string, comment, tokens = web)
    "SQL" -> highlightedCode(text, keyword, string, comment, tokens = sql)
    else -> highlightedCode(text, keyword, string, comment)
}
