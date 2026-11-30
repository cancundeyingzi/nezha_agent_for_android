package com.nezhahq.agent.util

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.CoroutineContext

class TcpConnectorTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test fun dnsTimeoutDoesNotWaitForNativeReturnAndDiscardsItsLateAddress() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val sockets = AtomicInteger()
        val connector = TcpConnector(resolve = {
            entered.complete(Unit)
            try { await(release); loopback } finally { returned.complete(Unit) }
        }, createSocket = { sockets.incrementAndGet(); RecordingSocket() })
        try {
            val result = async { runCatching { connector.connect("blocked.test", 80, 150) } }
            withTimeout(2_000) { entered.await() }
            val failure = withTimeout(2_000) { result.await().exceptionOrNull() }
            assertTrue("$failure", failure is SocketTimeoutException)
            assertFalse(returned.isCompleted)
            release.countDown()
            withTimeout(2_000) { returned.await() }
            assertEquals(0, sockets.get())
        } finally { release.countDown() }
    }

    @Test fun dnsCancellationReturnsImmediatelyAndStillOccupiesTheWorkerUntilNativeReturn() = runBlocking {
        val pool = TcpBlockingPool("dns-cancellation-test", 1, 1)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val sockets = AtomicInteger()
        val connector = TcpConnector(resolve = {
            if (it == "blocked") { entered.complete(Unit); await(release) }
            loopback
        }, createSocket = { sockets.incrementAndGet(); RecordingSocket() }, dnsPool = pool)
        val blocked = launch { connector.connect("blocked", 80, 5_000).close() }
        try {
            withTimeout(2_000) { entered.await(); blocked.cancelAndJoin() }
            // The first cancelled lookup is still native-blocked. One queued lookup fills the pool.
            val queued = async(start = CoroutineStart.UNDISPATCHED) { connector.connect("queued", 80, 5_000) }
            try {
                val failure = withTimeout(1_000) {
                    runCatching { connector.connect("rejected", 80, 5_000) }.exceptionOrNull()
                }
                assertTrue("$failure", failure is IOException && failure !is SocketTimeoutException)
                assertEquals(0, sockets.get())
                release.countDown()
                withTimeout(2_000) { queued.await() }.close()
                assertEquals(1, sockets.get())
            } finally { queued.cancelAndJoin() }
        } finally { release.countDown(); blocked.cancelAndJoin() }
    }

    @Test fun timeWaitingInDnsQueueConsumesTheEntireDeadlineWithoutStartingAnotherLookup() = runBlocking {
        val pool = TcpBlockingPool("dns-queue-test", 1, 1)
        val entered = CompletableDeferred<Unit>()
        val drained = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val lookups = AtomicInteger()
        val connector = TcpConnector(resolve = {
            lookups.incrementAndGet()
            if (it == "blocked") { entered.complete(Unit); await(release) }
            else drained.complete(Unit)
            loopback
        }, createSocket = { RecordingSocket() }, dnsPool = pool)
        val blocked = launch { connector.connect("blocked", 80, 5_000).close() }
        try {
            withTimeout(2_000) { entered.await() }
            val failure = withTimeout(2_000) {
                runCatching { connector.connect("expired-in-queue", 80, 100) }.exceptionOrNull()
            }
            assertTrue("$failure", failure is SocketTimeoutException)
            assertEquals(1, lookups.get())
            // Its queue entry must be removed even though the native worker remains blocked.
            val next = async(start = CoroutineStart.UNDISPATCHED) { connector.connect("next", 80, 5_000) }
            release.countDown()
            withTimeout(2_000) { next.await() }.close()
            withTimeout(2_000) { drained.await(); blocked.join() }
            assertEquals(2, lookups.get())
        } finally { release.countDown(); blocked.cancelAndJoin() }
    }

    @Test fun connectReceivesOnlyMonotonicTimeRemainingAfterDns() = runBlocking {
        val now = AtomicLong(10_000_000_000)
        val socket = RecordingSocket()
        val connector = TcpConnector(resolve = {
            now.addAndGet(3_250_000_000)
            loopback
        }, createSocket = { socket }, nanoTime = now::get)
        connector.connect("target.test", 8443, 5_000).close()
        assertEquals(1_750, socket.connectTimeout)
        assertEquals(InetSocketAddress(loopback, 8443), socket.address)
    }

    @Test fun deadlineExpiringAtDnsReturnDoesNotCreateASocket() = runBlocking {
        val now = AtomicLong()
        val sockets = AtomicInteger()
        val connector = TcpConnector(resolve = { now.set(5_000_000_000); loopback },
            createSocket = { sockets.incrementAndGet(); RecordingSocket() }, nanoTime = now::get)
        val failure = runCatching { connector.connect("target.test", 80, 5_000) }.exceptionOrNull()
        assertTrue("$failure", failure is SocketTimeoutException)
        assertEquals(0, sockets.get())
    }

    @Test fun connectQueueTimeAlsoReducesTheSocketTimeout() = runBlocking {
        val pool = TcpBlockingPool("connect-queue-test", 1, 1)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val now = AtomicLong()
        val socket = RecordingSocket()
        val created = CompletableDeferred<Unit>()
        val blocker = launch(start = CoroutineStart.UNDISPATCHED) {
            pool.run { entered.complete(Unit); await(release) }
        }
        try {
            withTimeout(2_000) { entered.await() }
            val connector = TcpConnector(resolve = { loopback }, createSocket = { created.complete(Unit); socket },
                nanoTime = now::get, connectPool = pool)
            val pending = async(start = CoroutineStart.UNDISPATCHED) { connector.connect("target.test", 80, 5_000) }
            withTimeout(2_000) { created.await() }
            now.set(4_000_000_000)
            release.countDown()
            withTimeout(2_000) { pending.await() }.close()
            assertEquals(1_000, socket.connectTimeout)
        } finally { release.countDown(); blocker.cancelAndJoin() }
    }

    @Test fun connectQueueCannotExtendTheTotalBudgetOrLeaveAnUnconnectedSocketOpen() = runBlocking {
        val pool = TcpBlockingPool("connect-expiry-test", 1, 1)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val socket = RecordingSocket()
        val blocker = launch(start = CoroutineStart.UNDISPATCHED) {
            pool.run { entered.complete(Unit); await(release) }
        }
        try {
            withTimeout(2_000) { entered.await() }
            val connector = TcpConnector(resolve = { loopback }, createSocket = { socket }, connectPool = pool)
            val failure = withTimeout(2_000) {
                runCatching { connector.connect("target.test", 80, 100) }.exceptionOrNull()
            }
            assertTrue("$failure", failure is SocketTimeoutException)
            assertTrue(socket.isClosed)
            assertEquals(-1, socket.connectTimeout)
        } finally { release.countDown(); blocker.cancelAndJoin() }
    }

    @Test fun cancellationClosesSocketAndDoesNotWaitForBrokenConnectToReturn() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val returned = CompletableDeferred<Unit>()
        val socket = RecordingSocket {
            entered.complete(Unit)
            await(release)
            returned.complete(Unit)
        }
        val connector = TcpConnector(resolve = { loopback }, createSocket = { socket })
        val job = launch { connector.connect("target.test", 80, 5_000).close(); fail("Cancelled connect returned") }
        try {
            withTimeout(2_000) { entered.await(); job.cancelAndJoin() }
            assertTrue(socket.isClosed)
            assertFalse(returned.isCompleted)
            release.countDown()
            withTimeout(2_000) { returned.await() }
            assertTrue(socket.isClosed)
        } finally { release.countDown(); job.cancelAndJoin() }
    }

    @Test fun totalDeadlineClosesSocketEvenIfConnectIgnoresItsTimeout() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val socket = RecordingSocket { entered.complete(Unit); await(release) }
        val connector = TcpConnector(resolve = { loopback }, createSocket = { socket })
        try {
            val result = async { runCatching { connector.connect("target.test", 80, 150) } }
            withTimeout(2_000) { entered.await() }
            val failure = withTimeout(2_000) { result.await().exceptionOrNull() }
            assertTrue("$failure", failure is SocketTimeoutException)
            assertTrue(socket.isClosed)
        } finally { release.countDown() }
    }

    @Test fun successfulSocketIsClosedWhenCancellationWinsBeforeDispatchToItsCaller() = runBlocking {
        val dispatches = LinkedBlockingQueue<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { dispatches.add(block) }
        }
        val dnsEntered = CompletableDeferred<Unit>()
        val dnsRelease = CountDownLatch(1)
        val connectEntered = CompletableDeferred<Unit>()
        val connectRelease = CountDownLatch(1)
        var delivered = false
        val socket = RecordingSocket { connectEntered.complete(Unit); await(connectRelease) }
        val connector = TcpConnector(resolve = { dnsEntered.complete(Unit); await(dnsRelease); loopback },
            createSocket = { socket })
        val job = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            connector.connect("target.test", 80, 5_000).use { delivered = true }
        }
        try {
            withTimeout(2_000) { dnsEntered.await() }
            dnsRelease.countDown()
            checkNotNull(dispatches.poll(2, TimeUnit.SECONDS)) { "DNS did not resume" }.run()
            withTimeout(2_000) { connectEntered.await() }
            connectRelease.countDown()
            val successDispatch = checkNotNull(dispatches.poll(2, TimeUnit.SECONDS)) { "Connect did not resume" }
            // Native connect has returned successfully and resumed, but the caller has not run yet.
            job.cancel()
            successDispatch.run()
            withTimeout(2_000) { job.join() }
            assertFalse(delivered)
            assertTrue(socket.isClosed)
        } finally {
            dnsRelease.countDown()
            connectRelease.countDown()
            job.cancel()
            // Drain a scheduled cancellation even when an earlier assertion failed.
            while (!job.isCompleted) {
                val dispatch = dispatches.poll(2, TimeUnit.SECONDS) ?: break
                dispatch.run()
            }
        }
    }

    @Test fun resolverFailureAndSocketFailurePropagateAndReleaseResources() = runBlocking {
        val dnsFailure = IOException("synthetic lookup failure")
        val resolvedFailure = runCatching {
            TcpConnector(resolve = { throw dnsFailure }).connect("target.test", 80, 5_000)
        }.exceptionOrNull()
        assertTrue(resolvedFailure is IOException)
        assertEquals(dnsFailure.message, resolvedFailure?.message)
        val socketFailure = IOException("synthetic connect failure")
        val socket = RecordingSocket { throw socketFailure }
        val connectedFailure = runCatching {
            TcpConnector(resolve = { loopback }, createSocket = { socket }).connect("target.test", 80, 5_000)
        }.exceptionOrNull()
        assertTrue(connectedFailure is IOException)
        assertEquals(socketFailure.message, connectedFailure?.message)
        assertTrue(socket.isClosed)
    }

    @Test fun ipv4Ipv6BracketedIpv6AndDomainRemainUsable() = runBlocking {
        for (host in listOf("127.0.0.1", "::1", "[::1]", "localhost")) {
            val socket = RecordingSocket()
            val connector = TcpConnector(createSocket = { socket })
            connector.connect(host, 8080, 5_000).close()
            assertTrue(host, (socket.address as InetSocketAddress).address.isLoopbackAddress)
        }
    }

    private class RecordingSocket(private val onConnect: () -> Unit = {}) : Socket() {
        @Volatile var connectTimeout = -1
        @Volatile var address: SocketAddress? = null
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            address = endpoint
            connectTimeout = timeout
            onConnect()
        }
    }

    private fun await(latch: CountDownLatch) {
        check(latch.await(10, TimeUnit.SECONDS)) { "Test did not release native worker" }
    }
}
