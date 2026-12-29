package com.nezhahq.agent.service

import com.nezhahq.agent.SilentLoggerRule
import com.nezhahq.agent.collector.GpuCollector
import com.nezhahq.agent.collector.GpuHardwareInfoCache
import com.nezhahq.agent.collector.GpuUsageSampler
import com.nezhahq.agent.collector.addGpuSample
import com.nezhahq.agent.collector.readGpuDumpsys
import com.nezhahq.agent.util.DashboardSessionTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import proto.Nezha.GeoIP
import proto.Nezha.Host
import proto.Nezha.Receipt
import proto.Nezha.State

class MetricReporterTest {
    @get:Rule val logger = SilentLoggerRule()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun slowGpuFallbackDoesNotDelayStateReceipts() = runBlocking<Unit> {
        val fallbackStarted = CompletableDeferred<Unit>()
        val fallbackFinished = CompletableDeferred<Unit>()
        val sampler = GpuUsageSampler(
            collect = {
                readGpuDumpsys { command, _ ->
                    if ("SurfaceFlinger" !in command) {
                        delay(750)
                        ""
                    } else {
                        fallbackStarted.complete(Unit)
                        try { awaitCancellation() } finally { fallbackFinished.complete(Unit) }
                    }
                }?.let(::listOf).orEmpty()
            },
            nowMillis = { System.nanoTime() / 1_000_000 },
            intervalMillis = 60_000
        )
        val sampling = launch { sampler.run { true } }
        val reported = Channel<State>(Channel.UNLIMITED)
        val receipts = Channel<Unit>(Channel.UNLIMITED)
        val reporter = MetricReporter(
            runtimeScope = this,
            collectHost = { Host.getDefaultInstance() },
            collectState = { State.newBuilder().setMemUsed(42L).addGpuSample { sampler.recent(true) }.build() },
            fetchGeoIp = { null },
            currentGeoIpReporter = { null },
            stateReportIntervalMillis = 10,
            stateReceiptTimeoutMillis = 500
        )
        val reporting = launch {
            reporter.reportState({ states -> channelFlow {
                states.collect {
                    reported.send(it)
                    send(Receipt.getDefaultInstance())
                }
            } }, onReceipt = { receipts.trySend(Unit) })
        }
        try {
            withTimeout(1_500) { fallbackStarted.await() }
            while (reported.tryReceive().isSuccess) Unit
            while (receipts.tryReceive().isSuccess) Unit
            withTimeout(750) {
                repeat(3) {
                    val state = reported.receive()
                    assertEquals(42L, state.memUsed)
                    assertEquals(0, state.gpuCount)
                    receipts.receive()
                }
            }
            withTimeout(3_000) { fallbackFinished.await() }
        } finally {
            sampling.cancelAndJoin()
            reporting.cancelAndJoin()
        }
    }

    @Test fun oldNetworkCompletionCannotClearANewerProbeAndParentCancellationJoinsAllProbes() = runBlocking {
        val parent = Job(coroutineContext[Job])
        val entered = Channel<Int>(Channel.UNLIMITED)
        val ended = Channel<Int>(Channel.UNLIMITED)
        val oldCleanupEntered = CompletableDeferred<Unit>()
        val releaseOldCleanup = CompletableDeferred<Unit>()
        var probes = 0
        val reporter = MetricReporter(CoroutineScope(coroutineContext + parent),
            collectHost = { error("not a handshake") }, collectState = { error("not a state stream") },
            fetchGeoIp = {
                val probe = ++probes
                entered.send(probe)
                try { awaitCancellation() } finally {
                    if (probe == 1) withContext(NonCancellable) {
                        oldCleanupEntered.complete(Unit)
                        releaseOldCleanup.await()
                    }
                    ended.trySend(probe)
                }
            }, currentGeoIpReporter = { error("cancelled probes must not report") }, handshakeTimeoutMillis = 60_000)
        try {
            reporter.onNetworkAvailable()
            assertEquals(1, withTimeout(5_000) { entered.receive() })
            reporter.onNetworkAvailable()
            withTimeout(5_000) { oldCleanupEntered.await() }
            assertEquals(2, withTimeout(5_000) { entered.receive() })
            releaseOldCleanup.complete(Unit)
            assertEquals(1, withTimeout(5_000) { ended.receive() })
            // Let the old completion callback run before the next network event.
            yield()
            reporter.onNetworkAvailable()
            assertEquals(2, withTimeout(5_000) { ended.receive() })
            assertEquals(3, withTimeout(5_000) { entered.receive() })
            withTimeout(5_000) { parent.cancelAndJoin() }
            assertEquals(3, withTimeout(5_000) { ended.receive() })
            reporter.onNetworkAvailable()
            yield()
            assertEquals("a late callback cannot detach work from the stopped runtime", 3, probes)
            assertTrue(parent.children.none())
        } finally {
            releaseOldCleanup.complete(Unit)
            withTimeout(5_000) { parent.cancelAndJoin() }
        }
    }

    @Test fun networkCallbackInvalidatesBeforeProbingButOrdinaryReconnectKeepsCache() = runBlocking {
        val reports = Channel<String>(Channel.UNLIMITED)
        var generation = 0
        val reporter = MetricReporter(this,
            collectHost = { Host.getDefaultInstance() }, collectState = { error("not a state stream") },
            fetchGeoIp = { GeoIP.newBuilder().setCountryCode(generation.toString()).build() },
            currentGeoIpReporter = { { metadata -> reports.send(metadata.countryCode) } },
            invalidateGeoIp = { generation++ })
        withTimeout(5_000) {
            reporter.reportInitial(this) {}
            assertEquals("0", reports.receive())
            reporter.onNetworkAvailable()
            assertEquals("1", reports.receive())
            reporter.reportInitial(this) {}
            assertEquals("1", reports.receive())
        }
    }

    @Test fun networkReportResolvesTheCurrentChannelAfterItsFetchCompletes() = runBlocking {
        val fetchEntered = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        val reported = Channel<Pair<Int, GeoIP>>(Channel.UNLIMITED)
        var channelGeneration = 1
        val geoIp = GeoIP.newBuilder().setCountryCode("TEST").build()
        val parent = Job(coroutineContext[Job])
        val reporter = MetricReporter(CoroutineScope(coroutineContext + parent),
            collectHost = { error("not a handshake") }, collectState = { error("not a state stream") },
            fetchGeoIp = { fetchEntered.complete(Unit); releaseFetch.await(); geoIp },
            currentGeoIpReporter = {
                val generation = channelGeneration
                val report: suspend (GeoIP) -> Unit = { metadata -> reported.send(generation to metadata) }
                report
            })
        try {
            reporter.onNetworkAvailable()
            withTimeout(5_000) { fetchEntered.await() }
            channelGeneration = 2
            releaseFetch.complete(Unit)
            assertEquals(2 to geoIp, withTimeout(5_000) { reported.receive() })
        } finally {
            releaseFetch.complete(Unit)
            withTimeout(5_000) { parent.cancelAndJoin() }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun missingStateReceiptCancelsTheOutgoingCollectorAndPropagatesTheDeadline() = runBlocking {
        val outgoingStarted = CompletableDeferred<Unit>()
        val outgoingStopped = CompletableDeferred<Unit>()
        val reporter = MetricReporter(this, { Host.getDefaultInstance() }, { State.getDefaultInstance() },
            { null }, { null }, stateReportIntervalMillis = 10, stateReceiptTimeoutMillis = 200)
        val failure = runCatching {
            reporter.reportState({ states -> channelFlow {
                val outgoing = launch {
                    try { states.collect { outgoingStarted.complete(Unit) } }
                    finally { outgoingStopped.complete(Unit) }
                }
                try { awaitCancellation() } finally { outgoing.cancel() }
            } }, { error("No receipt was sent") })
        }.exceptionOrNull()
        assertTrue(failure is DashboardSessionTimeoutException)
        assertTrue(outgoingStarted.isCompleted)
        assertTrue(outgoingStopped.isCompleted)
    }

    @Test fun initialReportsKeepHostThenGeoIpOrderAndDoNotFetchDuringConstruction() = runBlocking {
        val order = mutableListOf<String>()
        val host = Host.newBuilder().setVersion("synthetic").build()
        val geoIp = GeoIP.newBuilder().setCountryCode("TEST").build()
        val reported = CompletableDeferred<Unit>()
        val reporter = MetricReporter(this,
            collectHost = { order += "collect-host"; host },
            collectState = { error("not a state stream") },
            fetchGeoIp = { order += "fetch-geoip"; geoIp }, currentGeoIpReporter = {
                { metadata -> assertEquals(geoIp, metadata); order += "report-geoip"; reported.complete(Unit); Unit }
            })
        assertTrue(order.isEmpty())
        reporter.reportInitial(
            sessionScope = this,
            reportHost = { assertEquals(host, it); order += "report-host" })
        assertEquals(listOf("collect-host", "report-host"), order)
        withTimeout(5_000) { reported.await() }
        assertEquals(listOf("collect-host", "report-host", "fetch-geoip", "report-geoip"), order)
    }

    @Test fun firstGpuQueryFailureStillDeliversOneSupplementToTheSameSession() = runBlocking {
        val queries = AtomicInteger()
        val cache = GpuHardwareInfoCache(query = {
            if (queries.incrementAndGet() == 1) null else "Renderer" to "Vendor"
        }, nowMillis = { System.nanoTime() / 1_000_000 }, retryDelayMillis = 40L)
        val collector = GpuCollector(hardwareInfo = cache)
        val host = Host.newBuilder().setPlatform("Android").build()
        val reports = mutableListOf<Host>()
        val reporter = MetricReporter(this,
            collectHost = { host.toBuilder().addAllGpu(collector.getGpuNames()).build() },
            collectState = { error("not a state stream") },
            fetchGeoIp = { GeoIP.getDefaultInstance() }, currentGeoIpReporter = { {} },
            awaitGpuName = cache::awaitName)
        withTimeout(5_000) {
            reporter.reportInitial(this) { reports.add(it) }
        }
        assertEquals(listOf(host, host.toBuilder().addGpu("Renderer").build()), reports)
        assertEquals(2, queries.get())
    }

    @Test fun geoIpTimeoutRetriesInTheBackgroundAndRuntimeCancellationStopsTheRetry() = runBlocking {
        val fetchStopped = CompletableDeferred<Unit>()
        val retried = CompletableDeferred<Unit>()
        val parent = Job(coroutineContext[Job])
        var hosts = 0
        var attempts = 0
        val reporter = MetricReporter(CoroutineScope(coroutineContext + parent),
            { Host.getDefaultInstance() }, { State.getDefaultInstance() },
            fetchGeoIp = {
                if (++attempts == 2) retried.complete(Unit)
                try { awaitCancellation() } finally { fetchStopped.complete(Unit) }
            }, currentGeoIpReporter = { error("failed probes must not resolve a reporter") },
            geoIpFetchTimeoutMillis = 100, geoIpRetryDelayMillis = 10)
        try {
            withTimeout(5_000) { reporter.reportInitial(this) { hosts++ } }
            assertEquals(1, hosts)
            assertFalse(fetchStopped.isCompleted)
            withTimeout(5_000) { retried.await() }
            assertTrue(fetchStopped.isCompleted)
        } finally {
            withTimeout(5_000) { parent.cancelAndJoin() }
        }
        assertTrue(parent.children.none())
    }
}
