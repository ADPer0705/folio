package io.github.localfiles.app

import io.github.localfiles.app.ml.worker.BurstCircuitBreaker
import org.junit.Assert.assertEquals
import org.junit.Test

class BurstCircuitBreakerTest {

    @Test
    fun capsLane1At20PerHourAndSpillsOverflowToLane2() {
        val breaker = BurstCircuitBreaker(maxItemsPerHour = 20, windowMs = 3_600_000L)
        val first = breaker.allocate(3, nowMs = 1_000_000L)
        assertEquals(3, first.lane1Allowed)
        assertEquals(0, first.spillToLane2)

        val bulk = breaker.allocate(500, nowMs = 1_005_000L)
        assertEquals(17, bulk.lane1Allowed)
        assertEquals(483, bulk.spillToLane2)
        assertEquals(20, breaker.currentWindowCount(1_010_000L))

        // After 1 hour passes, quota resets
        val afterHour = breaker.allocate(5, nowMs = 1_005_000L + 3_600_001L)
        assertEquals(5, afterHour.lane1Allowed)
        assertEquals(0, afterHour.spillToLane2)
    }
}
