package com.nezhahq.agent.collector

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class NetworkStatsReaderTest {
    private val types = intArrayOf(1, 0, 9)

    @Test
    fun deniedOrUnavailableUsageAccessNeverStartsDeviceHistory() = runBlocking {
        val reader = NetworkStatsReader()
        val query: (Int) -> TrafficSnapshot? = { throw AssertionError("unexpected history query") }
        assertNull(reader.read(types, { false }, query))
        assertNull(reader.read(types, { throw SecurityException() }, query))
    }

    @Test
    fun timeoutFallsBackWithoutQueueingOrReplayingLateCounters() = runBlocking {
        val reader = NetworkStatsReader(timeoutMillis = 500)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val selector = TrafficSourceSelector()
        val candidates = listOf(TrafficSource.NETWORK_STATS, TrafficSource.TOTAL_TRAFFIC_STATS)
        val first = async {
            selector.read(candidates) { source ->
                if (source == TrafficSource.NETWORK_STATS) {
                    reader.read(types, { true }) {
                        calls.incrementAndGet()
                        entered.complete(Unit)
                        release.await(10, TimeUnit.SECONDS)
                        TrafficSnapshot(999_999, 999_999)
                    }
                } else TrafficCounters(TrafficSnapshot(5, 7))
            }
        }
        try {
            withTimeout(3_000) { entered.await() }
            assertEquals(TrafficSource.TOTAL_TRAFFIC_STATS, withTimeout(3_000) { first.await() }?.source)
            assertNull(reader.read(types, { true }) { throw AssertionError("queued behind stale call") })
        } finally {
            release.countDown()
        }
        val recovered = withTimeout(3_000) {
            var current: TrafficCounters? = null
            while (current == null) {
                delay(5)
                current = reader.read(types, { true }) { TrafficSnapshot(10, 20) }
            }
            current
        }
        assertEquals(TrafficSnapshot(30, 60), recovered.total)
        assertEquals(1, calls.get())
    }

    @Test
    fun shutdownDoesNotWaitForBlockedSystemCall() = runBlocking {
        val reader = NetworkStatsReader(timeoutMillis = 30_000)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val attempt = async {
            reader.read(types, { true }) {
                entered.complete(Unit)
                release.await(10, TimeUnit.SECONDS)
                null
            }
        }
        try {
            withTimeout(3_000) { entered.await(); attempt.cancelAndJoin() }
            assertTrue(attempt.isCancelled)
        } finally {
            release.countDown()
        }
    }
}
