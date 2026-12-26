package dev.aah.lab.compiler

import java.io.File
import java.lang.reflect.Modifier
import java.util.zip.ZipFile
import org.eclipse.jdt.internal.compiler.classfmt.ClassFileReader
import org.eclipse.jdt.internal.compiler.classfmt.ClassFormatException
import org.eclipse.jdt.internal.compiler.env.ClassSignature

internal data class CompiledClass(val name: String, val file: File)

/** Select JUnit entry points without loading project code. All compiled classes still go into DEX. */
internal fun compiledJUnitTargets(classes: List<CompiledClass>, classpath: List<File>): List<String> {
    val byName = classes.associateBy { it.name }
    val readers = mutableMapOf<String, ClassFileReader?>()
    fun metadata(name: String): ClassFileReader? {
        if (name in readers) return readers[name]
        val path = name.replace('.', '/') + ".class"
        val type = byName[name]?.let { ClassFileReader.read(it.file) } ?: try {
            classpath.firstNotNullOfOrNull { entry ->
                checkCompilationInterrupted()
                if (entry.isDirectory) File(entry, path).takeIf { it.isFile }?.let { ClassFileReader.read(it) }
                else if (entry.isFile) ZipFile(entry).use { zip ->
                    zip.getEntry(path)?.let { zip.getInputStream(it).use { bytes -> ClassFileReader.read(bytes, path) } }
                } else null
            }
        } catch (_: ClassFormatException) {
            // Dependencies need not be built by the bundled Java 8 compiler.
            null
        }
        readers[name] = type
        return type
    }

    fun runnable(type: CompiledClass): Boolean {
        var current = checkNotNull(metadata(type.name))
        if (!Modifier.isAbstract(current.modifiers)) return true
        // Ignore is not inherited: preserve JUnit's skipped receipt for this class only.
        if (current.annotations.orEmpty().any { it.typeName.concatToString() == "Lorg/junit/Ignore;" }) return true
        var suiteFactory = false
        var parameterized = false
        var customParametersFactory: Boolean? = null
        val visited = mutableSetOf(type.name)
        while (true) {
            checkCompilationInterrupted()
            // RunWith is inherited and takes precedence over JUnit 3's suite() factory.
            val annotations = current.annotations.orEmpty()
            val factory = annotations.find {
                it.typeName.concatToString() == "Lorg/junit/runners/Parameterized\$UseParametersRunnerFactory;"
            }
            if (factory != null && customParametersFactory == null) {
                val value = factory.elementValuePairs.find { it.name.concatToString() == "value" }?.value as? ClassSignature
                customParametersFactory = value != null && value.typeName.concatToString() !=
                    "Lorg/junit/runners/parameterized/BlockJUnit4ClassRunnerWithParametersFactory;"
            }
            val runner = annotations.find { it.typeName.concatToString() == "Lorg/junit/runner/RunWith;" }
            if (!parameterized && runner != null) {
                val value = runner.elementValuePairs.find { it.name.concatToString() == "value" }?.value as? ClassSignature
                when (value?.typeName?.concatToString()) {
                    "Lorg/junit/runners/JUnit4;", "Lorg/junit/runners/BlockJUnit4ClassRunner;",
                    "Lorg/junit/experimental/theories/Theories;" -> return false
                    "Lorg/junit/runners/Parameterized;" -> parameterized = true
                    else -> return true // Suite and custom runners need not instantiate the abstract class.
                }
            }
            if (parameterized && customParametersFactory != null) return customParametersFactory
            suiteFactory = suiteFactory || current.methods.orEmpty().any {
                it.selector.concatToString() == "suite" && it.methodDescriptor.concatToString().startsWith("()") &&
                    Modifier.isPublic(it.modifiers) && Modifier.isStatic(it.modifiers)
            }
            val parent = current.superclassName?.concatToString()?.replace('/', '.')
            if (parent == null || parent == "java.lang.Object") return !parameterized && suiteFactory
            check(visited.add(parent)) { "Circular superclass chain for ${type.name}." }
            // Missing metadata is not a reason to silently drop an intentional suite.
            current = metadata(parent) ?: return true
        }
    }
    return classes.asSequence().filter { it.name.endsWith("Test") && '$' !in it.file.name }
        .filter(::runnable).map { it.name }.sorted().toList()
}
