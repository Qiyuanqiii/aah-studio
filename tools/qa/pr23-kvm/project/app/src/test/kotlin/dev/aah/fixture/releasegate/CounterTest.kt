package dev.aah.fixture.releasegate

import org.junit.Assert.assertTrue
import org.junit.Test

class CounterTest {
    @Test fun increasesTheCount() {
        assertTrue(nextCount(0) > 0)
    }
}
