package com.nezhahq.agent.collector

import com.nezhahq.agent.SilentLoggerRule
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class GpuHardwareInfoCacheTest {
    @get:Rule val logger = SilentLoggerRule()

    @Test fun concurrentCollectorsReturnWhileOneQueryRunsAndReuseTheCompletePair() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queries = AtomicInteger()
        val expected = "Renderer" to "Vendor"
        val cache = GpuHardwareInfoCache(query = {
            queries.incrementAndGet()
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            expected
        })
        val callers = Executors.newFixedThreadPool(8)
        try {
            val reads = List(16) {
                callers.submit(Callable { GpuCollector(hardwareInfo = cache).getGpuNames() })
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            reads.forEach { assertTrue(it.get(2, TimeUnit.SECONDS).isEmpty()) }
            assertEquals(1, queries.get())
            release.countDown()
            assertEquals(expected.first, withTimeout(5_000) { cache.awaitName() })
            assertSame(expected, cache.cachedInfo)
            assertEquals(listOf(expected.first), GpuCollector(hardwareInfo = cache).getGpuNames())
            assertEquals(1, queries.get())
        } finally {
            release.countDown()
            callers.shutdownNow()
        }
    }

    @Test fun nullAndDriverFailureRetryOnlyAfterCooldownAndNeverReplaceSuccess() = runBlocking {
        val now = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
        val starts = mutableListOf<Long>()
        val cooldown = 40L
        val cache = GpuHardwareInfoCache(query = {
            starts.add(now())
            when (starts.size) {
                1 -> null
                2 -> throw UnsatisfiedLinkError("driver unavailable")
                else -> "Renderer" to "Vendor"
            }
        }, nowMillis = now, retryDelayMillis = cooldown)

        withTimeout(5_000) {
            assertEquals("Renderer", cache.awaitName())
            assertEquals("Renderer", cache.awaitName())
            assertEquals(3, starts.size)
            assertTrue(starts.zipWithNext().all { (first, next) -> next - first >= cooldown })
        }
    }

    @Test fun cancellingTheLastWaiterDuringCooldownLeavesNoBackgroundRetries() = runBlocking {
        val queries = AtomicInteger()
        val clockReads = AtomicInteger()
        val waitingForRetry = CompletableDeferred<Unit>()
        val cooldown = 100L
        val cache = GpuHardwareInfoCache(
            query = {
                queries.incrementAndGet()
                null
            },
            nowMillis = {
                // The worker records failure first, then the waiter reads the remaining cooldown.
                if (clockReads.incrementAndGet() == 2) waitingForRetry.complete(Unit)
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            },
            retryDelayMillis = cooldown
        )
        val waiter = launch { cache.awaitName() }
        withTimeout(5_000) {
            waitingForRetry.await()
            waiter.cancelAndJoin()
        }
        val queriesAtStop = queries.get()
        delay(cooldown * 2)
        assertEquals(queriesAtStop, queries.get())
        assertNull(cache.cachedInfo)
    }
}
