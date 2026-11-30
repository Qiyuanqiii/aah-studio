package dev.aah.apkpack

import java.io.File

internal data class ResourceLibrary(val archive: File, val directory: File, val manifest: File, val namespace: String)

private data class Symbol(val declaration: String, val type: String, val field: String, val value: String) {
    val key get() = "$type.$field"
}

/** Libraries' R.txt files describe members, while the final link assigns IDs and styleable indices. */
internal fun writeLibraryResourceSources(
    libraries: List<ResourceLibrary>,
    linkedSymbols: File,
    generated: File,
    appNamespace: String,
): List<File> {
    val symbols = readSymbols(linkedSymbols).associateBy(Symbol::key)
    return libraries.groupBy(ResourceLibrary::namespace).filterKeys { it != appNamespace }.mapNotNull { (namespace, members) ->
        val librarySymbols = members.flatMap { readSymbols(File(it.directory, "R.txt")) }.distinctBy(Symbol::key)
        if (librarySymbols.isEmpty()) return@mapNotNull null
        // Older AARs can list transitive symbols removed in the resolved version of another AAR.
        val resolved = librarySymbols.mapNotNull symbol@{ requested ->
            val linked = symbols[requested.key] ?: return@symbol null
            check(linked.declaration == requested.declaration) { "Android 资源符号类型冲突 $namespace.R.${requested.key}" }
            linked
        }
        if (resolved.isEmpty()) return@mapNotNull null
        val output = File(generated, namespace.replace('.', '/') + "/R.java")
        val parent = checkNotNull(output.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        output.bufferedWriter().use { writer ->
            writer.appendLine("package $namespace;")
            writer.appendLine("public final class R {")
            for ((type, fields) in resolved.groupBy(Symbol::type)) {
                writer.appendLine("    public static final class $type {")
                for (field in fields) {
                    writer.appendLine("        public static ${field.declaration} ${field.field} = ${field.value};")
                }
                writer.appendLine("    }")
            }
            writer.appendLine("}")
        }
        output
    }
}

private fun readSymbols(file: File): List<Symbol> {
    if (!file.isFile) return emptyList()
    return file.useLines { lines ->
        lines.filter { it.isNotBlank() }.map { line ->
            val fields = line.trim().split(Regex("\\s+"), limit = 4)
            check(fields.size == 4 && fields[0] in setOf("int", "int[]")) { "无效的资源符号 ${file.path}: $line" }
            Symbol(fields[0], fields[1], fields[2], fields[3])
        }.toList()
    }
}
