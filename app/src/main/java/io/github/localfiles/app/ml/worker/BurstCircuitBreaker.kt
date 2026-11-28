package io.github.localfiles.app.ml.worker

/**
 * Hard Burst Circuit Breaker for Lane 1 (Fast-Path AI on battery).
 * Caps battery AI indexing at 20 items/rolling hour; overflows automatically spill to Lane 2 (charging).
 */
class BurstCircuitBreaker(
    private val maxItemsPerHour: Int = 20,
    private val windowMs: Long = 3_600_000L
) {
    private val timestamps = ArrayDeque<Long>()

    data class Allocation(val lane1Allowed: Int, val spillToLane2: Int)

    @Synchronized
    fun allocate(requestedItems: Int, nowMs: Long = System.currentTimeMillis()): Allocation {
        if (requestedItems <= 0) return Allocation(0, 0)
        pruneExpired(nowMs)
        val remaining = (maxItemsPerHour - timestamps.size).coerceAtLeast(0)
        val allowed = minOf(requestedItems, remaining)
        repeat(allowed) { timestamps.addLast(nowMs) }
        return Allocation(
            lane1Allowed = allowed,
            spillToLane2 = requestedItems - allowed
        )
    }

    @Synchronized
    fun currentWindowCount(nowMs: Long = System.currentTimeMillis()): Int {
        pruneExpired(nowMs)
        return timestamps.size
    }

    private fun pruneExpired(nowMs: Long) {
        val cutoff = nowMs - windowMs
        while (timestamps.isNotEmpty() && timestamps.first() < cutoff) {
            timestamps.removeFirst()
        }
    }
}
