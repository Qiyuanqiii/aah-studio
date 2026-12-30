package dev.aah.lab

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import org.junit.Test

/** Standalone host probe; not part of the APK, production telemetry or the normal test suite. */
class MemoryExcerptProbe {
    @Volatile private var sink = ""

    // Baseline implementation at c7c9fed1. Compare against the actual production function.
    private fun old(text: String, limit: Int): String {
        val printable = text.filter { !it.isISOControl() || it in "\n\r\t" }
        if (printable.length <= limit) return printable
        val tail = limit / 4
        return printable.take(limit - tail - 5).dropLastWhile(Character::isHighSurrogate) +
            " […] " + printable.takeLast(tail).dropWhile(Character::isLowSurrogate)
    }

    private data class Case(val name: String, val samples: List<String>, val loops: Int)
    private data class Cost(val ns: Double, val bytes: Double)
    private fun Case.measure(new: Boolean, meter: ThreadMXBean?): Cost {
        val thread = Thread.currentThread().id
        val heap = meter?.getThreadAllocatedBytes(thread) ?: 0L
        val start = System.nanoTime()
        repeat(loops) {
            val value = samples[it % samples.size]
            sink = if (new) memoryExcerpt(value, 1024) else old(value, 1024)
        }
        val elapsed = System.nanoTime() - start
        val bytes = if (meter == null) -1.0 else (meter.getThreadAllocatedBytes(thread) - heap).toDouble() / loops
        return Cost(elapsed.toDouble() / loops, bytes)
    }

    @Test fun paired() {
        val meter = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)?.takeIf { it.isThreadAllocatedMemorySupported }
        meter?.isThreadAllocatedMemoryEnabled = true
        val reverse = java.lang.Boolean.getBoolean("aah.reverse")
        fun samples(size: Int, pattern: String) = (0..3).map { i ->
            val middle = (pattern + i).repeat(size / (pattern.length + 1) + 1)
            middle.take(size)
        }
        val scenarios = listOf(
            Case("short-clean", samples(96, "ordinary UTF-8 text 中🌏\n"), 8192),
            Case("short-controls", samples(96, "ordinary\u0000text\u000e"), 8192),
            Case("2K-mixed", samples(2048, "中🌏 end\tline\u0001"), 1024),
            Case("64K-clean", samples(65536, "generated source a = (x + y) / 2;\n"), 64),
            Case("512K-clean", samples(524288, "generated source a = (x + y) / 2;\n"), 12),
            Case("512K-mixed", samples(524288, "中🌏\u0000\u0085text\t\\\"\n"), 12),
            Case("control-tail", (0..3).map { ("$it line with text\n").repeat(140) + "\u0001".repeat(512 * 1024) }, 12),
            Case("all-controls", (0..3).map { (1 + it).toChar().toString().repeat(512 * 1024) }, 12),
        )
        for (case in scenarios) {
            for (text in case.samples) check(old(text, 1024) == memoryExcerpt(text, 1024))
            for (i in 0 until 6) {
                case.measure((i % 2 == 0) xor reverse, meter)
                case.measure((i % 2 != 0) xor reverse, meter)
            }
            repeat(15) { i ->
                val newFirst = (i % 2 != 0) xor reverse
                val first = case.measure(newFirst, meter)
                val second = case.measure(!newFirst, meter)
                val (old, new) = if (newFirst) second to first else first to second
                println("EXCERPT " + listOf(case.name, i, old.ns, new.ns, old.bytes, new.bytes).joinToString("\t"))
            }
        }
    }
}
