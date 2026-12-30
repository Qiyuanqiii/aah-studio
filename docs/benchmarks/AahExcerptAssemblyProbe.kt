import com.sun.management.ThreadMXBean
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.reflect.Method
import java.net.URLClassLoader
import java.security.MessageDigest

private class LoadedEntry(paths: List<File>) : AutoCloseable {
    // Isolate both Kotlin/JSON dependencies and the actual revision classes.
    private val loader = URLClassLoader(paths.map { it.toURI().toURL() }.toTypedArray(),
        ClassLoader.getPlatformClassLoader())
    val method: Method = loader.loadClass("dev.aah.lab.AahExcerptAssemblyEntry").getMethod("actual", String::class.java)
    override fun close() = loader.close()
}

@Volatile private var sink = ""

private fun measure(method: Method, text: String, repetitions: Int, bean: ThreadMXBean): Pair<Long, Long> {
    val thread = Thread.currentThread().id
    val allocated = bean.getThreadAllocatedBytes(thread)
    check(allocated >= 0)
    val start = System.nanoTime()
    repeat(repetitions) { sink = method.invoke(null, text) as String }
    val elapsed = System.nanoTime() - start
    val bytes = bean.getThreadAllocatedBytes(thread) - allocated
    check(bytes >= 0)
    return elapsed / repetitions to bytes / repetitions
}

private fun hash(text: String) = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

fun main(args: Array<String>) {
    require(args.size == 9)
    val (before, after, entry) = args.take(3)
    val dependencies = args.slice(3..6).map(::File)
    require(args.take(7).all { File(it).isFile })
    val reverse = args[7].toBooleanStrict()
    val smoke = args[8].toBooleanStrict()
    val warmup = if (smoke) 1 else 6
    val pairs = if (smoke) 1 else 15
    val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        ?: error("A JVM with per-thread allocation counters is required")
    require(bean.isThreadAllocatedMemorySupported)
    bean.isThreadAllocatedMemoryEnabled = true
    fun load(variant: String) = LoadedEntry(listOf(File(entry), File(variant)) + dependencies)
    load(before).use { baseline ->
        load(after).use { candidate ->
            val shapes = listOf(
                "under-cap" to "A".repeat(4096),
                "over-cap" to "A".repeat(524288),
                "over-cap-mixed" to "中🌏\u0000\u0085\nT".repeat(76000),
            )
            for ((name, text) in shapes) {
                val expected = baseline.method.invoke(null, text) as String
                check(expected == candidate.method.invoke(null, text))
                check(expected.toByteArray(Charsets.UTF_8).size <= 512 * 1024)
                check("\"type\":\"function_call_output\"" in expected && "\"call_id\":\"one\"" in expected)
                check((" […] " in expected) == (name != "under-cap"))
                println(listOf("FIXTURE", name, text.length, hash(text), hash(expected)).joinToString("\t"))
                for (n in -warmup until pairs) {
                    val newFirst = (n % 2 != 0) xor reverse
                    val loops = if (name == "under-cap") 24 else 6
                    val first = measure(if (newFirst) candidate.method else baseline.method, text, loops, bean)
                    val second = measure(if (newFirst) baseline.method else candidate.method, text, loops, bean)
                    val (old, new) = if (newFirst) second to first else first to second
                    if (n >= 0) println(listOf("ENTRY", name, n, if (newFirst) "BA" else "AB",
                        old.first, new.first, old.second, new.second).joinToString("\t"))
                }
                check(expected == baseline.method.invoke(null, text))
                check(expected == candidate.method.invoke(null, text))
            }
        }
    }
}
