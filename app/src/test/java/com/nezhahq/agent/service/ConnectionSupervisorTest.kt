package com.nezhahq.agent.service

import com.nezhahq.agent.SilentLoggerRule
import com.nezhahq.agent.collector.GpuCollector
import com.nezhahq.agent.collector.GpuHardwareInfoCache
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.grpc.GrpcConnectionState
import com.nezhahq.agent.grpc.GrpcTransportMode
import io.grpc.Status
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import proto.Nezha.TaskResult
import proto.Nezha.GeoIP
import proto.Nezha.Host
import proto.Nezha.State
import proto.Nezha.Receipt

class ConnectionSupervisorTest {
    @get:Rule val logger = SilentLoggerRule()

    @Test fun blockedGpuAcrossReconnectsOnlyUpdatesTheCurrentHostAndTheNextHandshakeUsesCache() = runBlocking {
        val release = CountDownLatch(1)
        val queries = AtomicInteger()
        val cache = GpuHardwareInfoCache(query = {
            queries.incrementAndGet()
            check(release.await(20, TimeUnit.SECONDS))
            "Renderer" to "Vendor"
        })
        val base = Host.newBuilder().setPlatform("Android").setMemTotal(1024).build()
        val reports = Channel<Pair<Int, Host>>(Channel.UNLIMITED)
        val online = Channel<Unit>(Channel.UNLIMITED)
        val tasks = Channel<Unit>(Channel.UNLIMITED)
        val failTasks = Channel<Unit>(Channel.UNLIMITED)
        val supplementFailed = CompletableDeferred<Unit>()
        val nextReceipt = CompletableDeferred<Unit>()
        val connection = RuntimeTestConnection().apply { connect() }
        var generation = 0
        val reporter = MetricReporter(this,
            collectHost = { base.toBuilder().addAllGpu(GpuCollector(hardwareInfo = cache).getGpuNames()).build() },
            collectState = { State.getDefaultInstance() }, fetchGeoIp = { GeoIP.getDefaultInstance() },
            currentGeoIpReporter = { {} }, stateReportIntervalMillis = 10, awaitGpuName = cache::awaitName)
        val supervisor = ConnectionSupervisor(connection, { state, _ ->
            if (state == GrpcConnectionState.CONNECTED) online.trySend(Unit)
        }, reportInitial = {
            val current = ++generation
            reporter.reportInitial(this) { host ->
                reports.send(current to host)
                if (current == 2 && host.gpuCount != 0) {
                    supplementFailed.complete(Unit)
                    throw IOException("test GPU report failure")
                }
            }
        }, reportState = { _, onReceipt ->
            val current = generation
            reporter.reportState({ states -> flow { states.collect { emit(Receipt.getDefaultInstance()) } } }) {
                onReceipt()
                if (current == 2 && supplementFailed.isCompleted) nextReceipt.complete(Unit)
            }
        }, dispatchTasks = {
            tasks.send(Unit)
            failTasks.receive()
            throw IOException("test reconnect")
        }, reconnectBackoff = ReconnectBackoffPolicy(jitter = BackoffJitter { 0 }))
        val running = launch { supervisor.run() }
        try {
            withTimeout(10_000) {
                repeat(2) { index ->
                    assertEquals(index + 1 to base, reports.receive())
                    online.receive()
                    tasks.receive()
                    if (index == 0) failTasks.send(Unit)
                }
                release.countDown()
                val withGpu = base.toBuilder().addGpu("Renderer").build()
                assertEquals(2 to withGpu, reports.receive())
                nextReceipt.await()
                failTasks.send(Unit)
                assertEquals(3 to withGpu, reports.receive())
                online.receive()
                tasks.receive()
            }
            assertTrue(reports.tryReceive().isFailure)
            assertEquals(1, queries.get())
        } finally {
            release.countDown()
            withTimeout(5_000) { running.cancelAndJoin() }
        }
    }

    @Test fun grpcStatusCancellationDuringShutdownDoesNotDisconnectOrPublishReconnect() = runBlocking {
        val connection = RuntimeTestConnection().apply { connect() }
        val entered = CompletableDeferred<Unit>()
        val states = mutableListOf<GrpcConnectionState>()
        val supervisor = ConnectionSupervisor(connection, { state, _ -> states += state },
            reportInitial = {
                entered.complete(Unit)
                try { awaitCancellation() } finally { throw Status.CANCELLED.asException() }
            },
            reportState = { _, _ -> fail("cancelled handshake must not report state") },
            dispatchTasks = { fail("cancelled handshake must not dispatch tasks") })
        val running = launch { supervisor.run() }
        withTimeout(5_000) { entered.await(); running.cancelAndJoin() }
        assertEquals(0, connection.disconnects)
        assertEquals(1, connection.connects)
        assertEquals(listOf(GrpcConnectionState.CONNECTING), states)
    }

    @Test fun cancelledHandshakeWhileRuntimeIsActiveUsesReconnectBackoff() = runBlocking {
        val connection = RuntimeTestConnection().apply { connect() }
        val ceilings = mutableListOf<Long>()
        val retried = CompletableDeferred<Unit>()
        val supervisor = ConnectionSupervisor(connection, { _, _ -> },
            reportInitial = {
                if (connection.connects == 1) throw CancellationException("handshake cancelled locally")
                retried.complete(Unit)
                awaitCancellation()
            },
            reportState = { _, _ -> error("handshake has not completed") },
            dispatchTasks = { error("handshake has not completed") },
            reconnectBackoff = ReconnectBackoffPolicy(jitter = BackoffJitter { ceilings += it; 0 }))
        val running = launch { supervisor.run() }
        try {
            withTimeout(5_000) { retried.await() }
            assertEquals(listOf(5_000L), ceilings)
            assertEquals(1, connection.disconnects)
        } finally { withTimeout(5_000) { running.cancelAndJoin() } }
    }

    @Test fun eitherStreamEndingAloneStopsItsPeerBeforeReconnecting() = runBlocking {
        for (endTasks in listOf(true, false)) for (cancelled in listOf(true, false)) {
            val connection = RuntimeTestConnection().apply { connect() }
            val peerStarted = CompletableDeferred<Unit>()
            val peerStopped = CompletableDeferred<Unit>()
            val retried = CompletableDeferred<Boolean>()
            suspend fun stream(shouldEnd: Boolean) {
                if (!shouldEnd) {
                    peerStarted.complete(Unit)
                    try { awaitCancellation() } finally { peerStopped.complete(Unit) }
                }
                peerStarted.await()
                if (cancelled) throw CancellationException("stream cancelled locally")
            }
            val supervisor = ConnectionSupervisor(connection, { _, _ -> },
                reportInitial = {
                    if (connection.connects > 1) {
                        retried.complete(peerStopped.isCompleted)
                        awaitCancellation()
                    }
                },
                reportState = { _, onReceipt -> onReceipt(); stream(!endTasks) },
                dispatchTasks = { stream(endTasks) },
                reconnectBackoff = ReconnectBackoffPolicy(jitter = BackoffJitter { 0 }))
            val running = launch { supervisor.run() }
            try {
                assertTrue(withTimeout(5_000) { retried.await() })
                assertEquals(2, connection.connects)
                assertEquals(listOf(true), connection.preservedStates)
            } finally { withTimeout(5_000) { running.cancelAndJoin() } }
        }
    }

    @Test fun shutdownDuringZeroDelayBackoffDoesNotCreateANewChannel() = runBlocking {
        val connection = RuntimeTestConnection().apply { connect() }
        lateinit var running: Job
        val supervisor = ConnectionSupervisor(connection, { _, _ -> },
            reportInitial = { throw IOException("handshake failed") },
            reportState = { _, _ -> error("handshake has not completed") },
            dispatchTasks = { error("handshake has not completed") },
            reconnectBackoff = ReconnectBackoffPolicy(jitter = BackoffJitter { running.cancel(); 0 }))
        running = launch(start = CoroutineStart.LAZY) { supervisor.run() }
        withTimeout(5_000) { running.join() }
        assertEquals(1, connection.disconnects)
        assertEquals(1, connection.connects)
    }

    @Test fun geoIpTimeoutAndFailuresNeverPreventOnlineOrRestartTheHealthyStreams() = runBlocking {
        val parent = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + parent)
        val connection = RuntimeTestConnection().apply { connect() }
        val online = CompletableDeferred<Unit>()
        val tasksStarted = CompletableDeferred<Unit>()
        val eventuallyReported = CompletableDeferred<Unit>()
        var attempts = 0
        var reports = 0
        var stateStreams = 0
        val reporter = MetricReporter(scope, { Host.getDefaultInstance() }, { State.getDefaultInstance() },
            fetchGeoIp = {
                when (++attempts) {
                    1 -> awaitCancellation()
                    2 -> throw IOException("synthetic GeoIP failure")
                    else -> GeoIP.getDefaultInstance()
                }
            }, currentGeoIpReporter = {
                {
                    if (++reports == 1) throw IOException("synthetic metadata RPC failure")
                    eventuallyReported.complete(Unit)
                    Unit
                }
            }, stateReportIntervalMillis = 10, geoIpFetchTimeoutMillis = 100, geoIpRetryDelayMillis = 10)
        val supervisor = ConnectionSupervisor(connection,
            { state, _ -> if (state == GrpcConnectionState.CONNECTED) online.complete(Unit) },
            reportInitial = { reporter.reportInitial(this) {} },
            reportState = { _, onReceipt ->
                stateStreams++
                reporter.reportState({ states -> flow { states.collect { emit(Receipt.getDefaultInstance()) } } }, onReceipt)
            }, dispatchTasks = { tasksStarted.complete(Unit); awaitCancellation() })
        scope.launch { supervisor.run() }
        try {
            withTimeout(5_000) { online.await(); tasksStarted.await(); eventuallyReported.await() }
            assertEquals(4, attempts)
            assertEquals(2, reports)
            assertEquals(1, stateStreams)
            assertEquals(1, connection.connects)
            assertEquals(0, connection.disconnects)
        } finally { withTimeout(5_000) { parent.cancelAndJoin() } }
        assertTrue(parent.children.none())
    }

    @Test fun onlyTheFirstReceiptInEachAttemptResetsBackoff() = runBlocking {
        val ceilings = mutableListOf<Long>()
        val backoff = ReconnectBackoffPolicy(jitter = BackoffJitter { ceilings += it; 0 })
        backoff.nextDelayMillis()
        backoff.nextDelayMillis()
        val connection = RuntimeTestConnection().apply { connect() }
        val callbacks = Channel<() -> Unit>(Channel.UNLIMITED)
        val failTasks = Channel<Unit>(Channel.UNLIMITED)
        val states = mutableListOf<GrpcConnectionState>()
        val supervisor = ConnectionSupervisor(connection, { state, _ -> states += state }, {},
            reportState = { _, onReceipt -> callbacks.send(onReceipt); awaitCancellation() },
            dispatchTasks = { failTasks.receive(); throw IOException("synthetic stream failure") },
            reconnectBackoff = backoff)
        val running = launch { supervisor.run() }
        try {
            val first = withTimeout(5_000) { callbacks.receive() }
            first()
            backoff.nextDelayMillis()
            first()
            backoff.nextDelayMillis()
            failTasks.send(Unit)
            val second = withTimeout(5_000) { callbacks.receive() }
            second()
            backoff.nextDelayMillis()
            assertEquals(listOf(5_000L, 10_000L, 5_000L, 10_000L, 20_000L, 5_000L), ceilings)
            assertEquals(2, states.count { it == GrpcConnectionState.CONNECTED })
            assertEquals(2, connection.connects)
        } finally { withTimeout(5_000) { running.cancelAndJoin() } }
    }

    @Test fun consecutiveHandshakeFailuresKeepBackingOffAndNeverStartEitherContinuousStream() = runBlocking {
        val ceilings = mutableListOf<Long>()
        val reachedFourthAttempt = CompletableDeferred<Unit>()
        var attempts = 0
        var continuousStarts = 0
        val connection = RuntimeTestConnection().apply { connect() }
        val supervisor = ConnectionSupervisor(connection, { _, _ -> },
            reportInitial = {
                if (++attempts < 4) throw AssertionError("synthetic handshake failure")
                reachedFourthAttempt.complete(Unit)
                awaitCancellation()
            },
            reportState = { _, _ -> continuousStarts++; awaitCancellation() },
            dispatchTasks = { continuousStarts++; awaitCancellation() },
            reconnectBackoff = ReconnectBackoffPolicy(jitter = BackoffJitter { ceilings += it; 0 }))
        val running = launch { supervisor.run() }
        try {
            withTimeout(5_000) { reachedFourthAttempt.await() }
            assertEquals(listOf(5_000L, 10_000L, 20_000L), ceilings)
            assertEquals(0, continuousStarts)
            assertEquals(4, connection.connects)
            assertEquals(3, connection.disconnects)
        } finally { withTimeout(5_000) { running.cancelAndJoin() } }
    }

    @Test fun authenticationAndTlsAndExplicitPlaintextFailuresPreserveTheirStatusAndTransport() = runBlocking {
        val cases = listOf(
            Triple(GrpcTransportMode.TLS, Status.UNAUTHENTICATED.asRuntimeException(), GrpcConnectionState.AUTH_FAILED),
            Triple(GrpcTransportMode.TLS, SSLHandshakeException("synthetic certificate failure"), GrpcConnectionState.RECONNECTING),
            Triple(GrpcTransportMode.PLAINTEXT, IOException("synthetic transport failure"), GrpcConnectionState.PLAINTEXT_RECONNECTING)
        )
        for ((mode, failure, failedState) in cases) {
            val connection = RuntimeTestConnection(mode).apply { connect() }
            val states = mutableListOf<GrpcConnectionState>()
            val retried = CompletableDeferred<Unit>()
            var attempts = 0
            val supervisor = ConnectionSupervisor(connection, { state, _ -> states += state },
                reportInitial = {
                    if (++attempts == 1) throw failure
                    retried.complete(Unit)
                    awaitCancellation()
                }, reportState = { _, _ -> error("handshake has not completed") },
                dispatchTasks = { error("handshake has not completed") },
                reconnectBackoff = ReconnectBackoffPolicy(jitter = BackoffJitter { 0 }))
            val running = launch { supervisor.run() }
            try {
                withTimeout(5_000) { retried.await() }
                val connecting = if (mode == GrpcTransportMode.TLS) GrpcConnectionState.CONNECTING
                    else GrpcConnectionState.PLAINTEXT_CONNECTING
                assertEquals(listOf(connecting, failedState, connecting), states)
                assertEquals(mode, connection.transportMode)
                assertEquals(2, connection.connects)
                assertEquals(listOf(true), connection.preservedStates)
            } finally { withTimeout(5_000) { running.cancelAndJoin() } }
        }
        assertTrue(logger.messages.any { it.contains("不自动切换明文") })
    }

    @Test fun componentConstructionDoesNotCollectDiscoverBackendsOrCreateChildWork() = runBlocking {
        val parent = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + parent)
        val connection = RuntimeTestConnection()
        try {
            MetricReporter(scope,
                collectHost = { error("eager host/root discovery") },
                collectState = { error("eager metric collection") },
                fetchGeoIp = { error("eager network fetch") },
                currentGeoIpReporter = { error("eager connection lookup") })
            TaskDispatcher(RemoteCapabilities(), createMcpSession = { _, _ -> error("eager backend creation") },
                executeShortTask = { _, _ -> error("eager task execution") })
            StreamSessionManager(scope, Channel<TaskResult>(),
                runSession = { error("eager legacy session") }, parseRequest = { error("eager parsing") })
            ConnectionSupervisor(connection, { _, _ -> error("eager status publication") },
                { error("eager handshake") }, { _, _ -> error("eager state stream") }, { error("eager tasks") })
            assertEquals(0, connection.connects)
            assertTrue(parent.children.none())
        } finally { parent.cancelAndJoin() }
    }
}
