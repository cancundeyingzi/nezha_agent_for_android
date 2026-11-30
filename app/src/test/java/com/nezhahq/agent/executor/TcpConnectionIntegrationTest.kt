package com.nezhahq.agent.executor

import com.nezhahq.agent.SilentLoggerRule
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.task.TaskTypes
import com.nezhahq.agent.util.TcpConnector
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.MethodDescriptor
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import proto.Nezha.Task
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub

class TcpConnectionIntegrationTest {
    @get:Rule val logger = SilentLoggerRule()
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test fun realTcpTaskUsesFiveSecondTotalDnsBudget() = runBlocking {
        val now = AtomicLong()
        val sockets = AtomicInteger()
        val connector = TcpConnector(resolve = { now.addAndGet(5_000_000_000); loopback },
            createSocket = { sockets.incrementAndGet(); Socket() }, nanoTime = now::get)
        val result = TaskExecutor.executeTask(task(), RemoteCapabilities(), connector)
        assertFalse(result.successful)
        assertTrue(result.data, result.data.contains("total deadline"))
        assertEquals(0, sockets.get())
    }

    @Test fun realTcpTaskCancellationDoesNotWaitForDnsAndNeverCreatesALateSocket() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val sockets = AtomicInteger()
        val connector = TcpConnector(resolve = {
            entered.complete(Unit)
            try { check(release.await(10, TimeUnit.SECONDS)); loopback }
            finally { returned.complete(Unit) }
        }, createSocket = { sockets.incrementAndGet(); Socket() })
        val running = launch { TaskExecutor.executeTask(task(), RemoteCapabilities(), connector); fail("Cancelled task returned") }
        try {
            withTimeout(2_000) { entered.await(); running.cancelAndJoin() }
            assertFalse(returned.isCompleted)
            release.countDown()
            withTimeout(2_000) { returned.await() }
            assertEquals(0, sockets.get())
        } finally { release.countDown(); running.cancelAndJoin() }
    }

    @Test fun realNatCancellationDoesNotWaitForDnsAndNeverCreatesALateSocket() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val sockets = AtomicInteger()
        val connector = TcpConnector(resolve = {
            entered.complete(Unit)
            try { check(release.await(10, TimeUnit.SECONDS)); loopback }
            finally { returned.complete(Unit) }
        }, createSocket = { sockets.incrementAndGet(); Socket() })
        val nat = NatManager(unusedStub(), "dns-cancel", "synthetic.test:443", connector)
        val running = launch { nat.run(); fail("Cancelled NAT returned") }
        try {
            withTimeout(2_000) { entered.await(); running.cancelAndJoin() }
            assertFalse(returned.isCompleted)
            release.countDown()
            withTimeout(2_000) { returned.await() }
            assertEquals(0, sockets.get())
        } finally { release.countDown(); running.cancelAndJoin(); nat.close() }
    }

    @Test fun realNatPassesOnlyRemainderOfTenSecondBudgetToConnect() = runBlocking {
        val now = AtomicLong()
        val timeout = CompletableDeferred<Int>()
        val socket = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeoutMillis: Int) { timeout.complete(timeoutMillis) }
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream() = ByteArrayOutputStream()
        }
        val connector = TcpConnector(resolve = { now.addAndGet(6_000_000_000); loopback },
            createSocket = { socket }, nanoTime = now::get)
        // The stream/EOF may end the session immediately; its local connect is still the real path.
        val nat = NatManager(unusedStub(), "remaining-budget", "synthetic.test:443", connector)
        withTimeout(2_000) { nat.run() }
        assertEquals(4_000, withTimeout(2_000) { timeout.await() })
        assertTrue(socket.isClosed)
    }

    private fun task() = Task.newBuilder().setId(3).setType(TaskTypes.TCP_PING).setData("synthetic.test:443").build()

    private fun unusedStub() = NezhaServiceCoroutineStub(object : Channel() {
        override fun authority() = "synthetic-dashboard"
        override fun <ReqT : Any?, RespT : Any?> newCall(
            methodDescriptor: MethodDescriptor<ReqT, RespT>, callOptions: CallOptions
        ): ClientCall<ReqT, RespT> = throw IllegalStateException("No Dashboard RPC expected")
    })
}
