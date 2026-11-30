package dev.aah.sample.modularcounter

import dev.aah.counter.CounterMath
import org.junit.Assert.assertEquals
import org.junit.Test

class CounterTest {
    @Test fun incrementsByTwo() { assertEquals(2, CounterMath.next(0, "02")) }
    @Test fun usesTheProvidedHexStep() { assertEquals(20, CounterMath.next(5, "0f")) }
}
