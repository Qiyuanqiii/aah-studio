package dev.aah.lab

import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Assert.*

class StudioWorkWindowMatrixTest {
    private data class Row(val a: Int, val id: Long)

    @Test fun restoringRowsInsideASavedWindowAcrossAttemptsPreservesTheOrderedSuffix() = runBlocking {
        var cases = 0
        for (n in listOf(10, 16, 23)) for (size in 2..4) for (cut in 1 until n) {
            val rows = (1..n).map { i -> if (i <= cut) Row(1, 11L * i) else Row(2, 17L * (i - cut)) }
            for (gap in 1 until n - 1) for (width in listOf(1, 2, 3)) {
                val hidden = rows.drop(gap).take(width).toMutableSet()
                if (rows.last() in hidden) continue
                fun read(c: StudioPublicWorkCursor?): StudioPublicWorkPage {
                    val xs = rows.filter { it !in hidden && (c == null || it.a < c.attempt ||
                        (it.a == c.attempt && (c.rowId == null || it.id <= c.rowId))) }.takeLast(size)
                    val pred = xs.firstOrNull()?.let { rows.getOrNull(rows.indexOf(it) - 1) }
                    return StudioPublicWorkPage(xs.groupBy { it.a }.map { (a, group) ->
                        StudioPublicWorkAttempt(a, group.map { StudioPublicWorkStep(it.id, StudioPublicWorkKind.READ_FILE, StudioPublicWorkState.PASSED) })
                    }, pred?.let { StudioPublicWorkCursor(it.a, if (it.a == xs.first().a) it.id else null) })
                }
                fun ids(page: StudioPublicWorkPage?) = requireNotNull(page).attempts.flatMap { a -> a.steps.map { Row(a.number, it.id) } }
                val head = read(null)
                var p = StudioWorkPaging()
                // Start from a complete, known old page; do not count initial unreadable endpoints.
                var depth = 0
                var hasBrokenBoundary = false
                while (p.visible(head)!!.before != null && depth < 5) {
                    val prev = read(p.visible(head)!!.before)
                    if (prev.attempts.isEmpty()) { hasBrokenBoundary = true; break }
                    p = p.earlier(head, ::read)
                    if (p.incomplete) { hasBrokenBoundary = true; break }
                    depth++
                }
                if (hasBrokenBoundary || depth < 2) continue
                val boundary = ids(p.visible(head)).last()
                val expected = rows.drop(rows.indexOf(boundary) + 1)
                hidden.clear()
                val live = read(null)
                val seen = mutableListOf<Row>()
                var taps = 0
                do {
                    val was = ids(p.visible(live))
                    p = p.later(live, ::read)
                    val now = ids(p.visible(live))
                    if (now != was) seen += now
                    assertTrue("nonadvancing n=$n,size=$size,cut=$cut,gap=$gap,width=$width", ++taps < 4*n)
                } while (p.hasNewer(live))
                assertEquals("n=$n,size=$size,cut=$cut,gap=$gap,width=$width,boundary=$boundary", expected, seen)
                cases++
            }
        }
        println("Restored-window cross-attempt cases: $cases")
        assertTrue(cases > 1000)
    }
}
