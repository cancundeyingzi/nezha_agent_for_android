package com.nezhahq.agent.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nezhahq.agent.core.model.AgentConfig
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.task.TaskTypes
import com.nezhahq.agent.grpc.GrpcConnection
import com.nezhahq.agent.grpc.GrpcTransportMode
import com.nezhahq.agent.service.AgentRuntime
import com.nezhahq.agent.service.RuntimeKeepAliveFactory
import com.nezhahq.agent.service.RuntimeNetworkRegistrar
import com.nezhahq.agent.service.RuntimeNetworkRegistration
import com.nezhahq.agent.service.keepalive.KeepAliveController
import com.nezhahq.agent.service.keepalive.KeepAliveResource
import com.nezhahq.agent.util.TcpConnector
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel as CoroutineChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import proto.Nezha
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub

@RunWith(AndroidJUnit4::class)
class RuntimeTcpDeadlineRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test fun runtimeRecreationStopsRealTcpAndNatTasksBeforeTheirBlockedNativeDnsReturns() = runBlocking {
        val entered = CoroutineChannel<String>(CoroutineChannel.UNLIMITED)
        val returned = CoroutineChannel<Unit>(CoroutineChannel.UNLIMITED)
        val release = CountDownLatch(1)
        val sockets = AtomicInteger()
        // Defaults use the same process-owned DNS/connection pools as production.
        val connector = TcpConnector(resolve = { host ->
            entered.trySend(host).getOrThrow()
            try {
                check(release.await(30, TimeUnit.SECONDS)) { "Test did not release DNS" }
                loopback
            } finally { returned.trySend(Unit).getOrThrow() }
        }, createSocket = { sockets.incrementAndGet(); Socket() })
        val runtimes = mutableListOf<AgentRuntime>()
        try {
            repeat(2) { generation ->
                val connection = ScriptedConnection(tasks("tcp-$generation.test:443", "nat-$generation.test:443"))
                val runtime = runtime(connection, connector)
                runtimes += runtime
                runtime.start()
                val hosts = withTimeout(15_000) { setOf(entered.receive(), entered.receive()) }
                assertEquals(setOf("tcp-$generation.test", "nat-$generation.test"), hosts)
                withTimeout(3_000) { runtime.stop() }
                assertTrue(connection.closed)
                assertTrue("Runtime.stop waited for native DNS", returned.tryReceive().isFailure)
                assertEquals(0, sockets.get())
            }
            // Four DNS calls are still charged to the one process pool, despite two stopped runtimes.
            release.countDown()
            withTimeout(5_000) { repeat(4) { returned.receive() } }
            assertEquals("Late DNS must not create sockets for cancelled sessions", 0, sockets.get())
        } finally {
            release.countDown()
            withTimeout(10_000) { runtimes.forEach { it.stop() } }
        }
    }

    @Test fun realRuntimeTcpAndNatUseControlledDnsAndRealLoopbackSocketsAndStopClosesNatPeer() = runBlocking {
        LoopbackPeer().use { tcpPeer ->
            LoopbackPeer().use { natPeer ->
                val hosts = CoroutineChannel<String>(CoroutineChannel.UNLIMITED)
                val connector = TcpConnector(resolve = { hosts.trySend(it).getOrThrow(); loopback })
                val connection = ScriptedConnection(tasks("tcp.test:${tcpPeer.port}", "nat.test:${natPeer.port}"))
                val runtime = runtime(connection, connector)
                try {
                    runtime.start()
                    withTimeout(15_000) {
                        tcpPeer.accepted.await()
                        natPeer.accepted.await()
                        tcpPeer.closed.await()
                        connection.natHandshake.await()
                        val result = connection.taskResult.await()
                        assertTrue(result.data, result.successful)
                        assertEquals(setOf("tcp.test", "nat.test"), setOf(hosts.receive(), hosts.receive()))
                    }
                    assertFalse("NAT must remain live until runtime stop", natPeer.closed.isCompleted)
                    withTimeout(3_000) { runtime.stop(); natPeer.closed.await() }
                    assertTrue(connection.closed)
                } finally { withTimeout(10_000) { runtime.stop() } }
            }
        }
    }

    @Test fun optimizedIcmpLoopbackSurvivesRepeatedRuntimeStartup() = runBlocking {
        // Exercise the optimized APK on ART. Output parser tests never construct a ping process.
        repeat(3) {
            val result = runSingleTask(TaskTypes.ICMP_PING, "127.0.0.1", RemoteCapabilities())
            assertEquals(TaskTypes.ICMP_PING, result.type)
            assertTrue("ICMP loopback failed: ${result.data}", result.successful)
        }
    }

    private suspend fun runSingleTask(type: Long, data: String, grants: RemoteCapabilities): Nezha.TaskResult {
        val task = Nezha.Task.newBuilder().setId(1).setType(type).setData(data).build()
        val connection = ScriptedConnection(listOf(task))
        val runtime = runtime(connection, TcpConnector(resolve = { loopback }), grants)
        return try {
            runtime.start()
            withTimeout(15_000) { connection.taskResult.await() }
        } finally { withTimeout(10_000) { runtime.stop() } }
    }

    @Test fun workspaceTasksUseTheRealDispatcherAndApplicationWorkspace() = runBlocking {
        val workspace = java.io.File(deviceApplication.filesDir, "mcp-workspace").apply { mkdir() }
        val directory = java.io.File(workspace, java.util.UUID.randomUUID().toString()).apply { check(mkdir()) }
        val file = java.io.File(directory, "note.txt")
        val grants = RemoteCapabilities(fileManagerEnabled = true, mcpWriteEnabled = true,
            mcpDeleteEnabled = true, mcpWorkDirectory = directory.path, configQueryEnabled = true)
        suspend fun call(type: Long, data: String) = runSingleTask(type, data, grants)
        try {
            val config = call(TaskTypes.REPORT_CONFIG, "")
            assertFalse("Plaintext must reject config query", config.successful)
            val created = call(TaskTypes.FS_WRITE, org.json.JSONObject()
                .put("path", file.path).put("content", "hello").toString())
            assertTrue(created.data, created.successful)
            val fields = org.json.JSONObject(created.data)
            if (fields.optString("error") == "capability_unavailable" && android.os.Build.VERSION.SDK_INT <= 25) {
                assertFalse(file.exists())
            } else {
                assertFalse(created.data, fields.has("error"))
                assertEquals(5, fields.getInt("size"))
                assertEquals("hello", file.readText())
                val removed = call(TaskTypes.FS_DELETE, org.json.JSONObject().put("path", file.path).toString())
                assertTrue(removed.data, removed.successful)
                assertEquals(1, org.json.JSONObject(removed.data).getInt("deleted_count"))
                assertFalse(file.exists())
            }
        } finally { file.delete(); directory.delete() }
    }

    private fun runtime(connection: ScriptedConnection, connector: TcpConnector,
                        grants: RemoteCapabilities = RemoteCapabilities(natEnabled = true)): AgentRuntime {
        val disabled = object : KeepAliveResource {
            override suspend fun setEnabled(enabled: Boolean) = Unit
            override suspend fun close() = Unit
        }
        return AgentRuntime(deviceApplication,
            AgentConfig("127.0.0.1", 12345, "synthetic", "tcp-deadline-regression", false, false,
                remoteCapabilities = grants),
            statusSink = { _, _ -> }, grpcConnection = connection,
            networkRegistrar = RuntimeNetworkRegistrar { RuntimeNetworkRegistration {} },
            keepAliveFactory = RuntimeKeepAliveFactory { _, _ -> KeepAliveController(disabled, disabled, disabled, disabled) },
            fetchGeoIp = { null }, tcpConnector = connector)
    }

    private fun tasks(tcpTarget: String, natTarget: String) = listOf(
        Nezha.Task.newBuilder().setId(1).setType(TaskTypes.TCP_PING).setData(tcpTarget).build(),
        Nezha.Task.newBuilder().setId(2).setType(TaskTypes.NAT)
            .setData("""{"StreamID":"nat-deadline","Host":"$natTarget"}""").build()
    )

    /** Only Dashboard transport is scripted; runtime, dispatcher, executor, NAT and sockets are real. */
    private class ScriptedConnection(private val tasks: List<Nezha.Task>) : GrpcConnection {
        @Volatile var closed = false
        val taskResult = CompletableDeferred<Nezha.TaskResult>()
        val natHandshake = CompletableDeferred<Unit>()
        override val transportMode = GrpcTransportMode.PLAINTEXT
        override val stub = NezhaServiceCoroutineStub(object : Channel() {
            override fun authority() = "synthetic-dashboard"
            override fun <ReqT : Any?, RespT : Any?> newCall(
                methodDescriptor: MethodDescriptor<ReqT, RespT>, callOptions: CallOptions
            ): ClientCall<ReqT, RespT> = object : ClientCall<ReqT, RespT>() {
                private lateinit var listener: Listener<RespT>
                private val method = methodDescriptor.fullMethodName.substringAfterLast('/')
                private val pending = ArrayDeque<Any>()
                private var demand = 0L
                private var done = false
                private var sent = false
                @Synchronized override fun start(responseListener: Listener<RespT>, headers: Metadata) {
                    listener = responseListener
                    listener.onReady()
                }
                @Synchronized override fun isReady() = !done
                @Synchronized override fun request(numMessages: Int) {
                    demand += numMessages
                    if (method == "RequestTask" && !sent) { sent = true; pending.addAll(tasks) }
                    drain()
                }
                @Synchronized override fun sendMessage(value: ReqT) {
                    when (method) {
                        "RequestTask" -> (value as Nezha.TaskResult).let { if (it.id == 1L) taskResult.complete(it) }
                        "IOStream" -> natHandshake.complete(Unit)
                        "ReportSystemState" -> { pending.add(Nezha.Receipt.getDefaultInstance()); drain() }
                    }
                }
                @Synchronized override fun halfClose() {
                    if (method == "ReportSystemInfo2") {
                        pending.add(Nezha.Uint64Receipt.getDefaultInstance())
                        drain()
                    }
                }
                @Synchronized override fun cancel(message: String?, cause: Throwable?) = finish(Status.CANCELLED)
                @Suppress("UNCHECKED_CAST")
                private fun drain() {
                    while (!done && demand > 0 && pending.isNotEmpty()) {
                        demand--
                        listener.onMessage(pending.removeFirst() as RespT)
                        // grpc-kotlin's sender may half-close before the receiver calls request(1).
                        if (method == "ReportSystemInfo2") finish(Status.OK)
                    }
                }
                private fun finish(status: Status) {
                    if (!done) { done = true; listener.onClose(status, Metadata()) }
                }
            }
        })
        override fun connect() = Unit
        override fun disconnect(preserveConnectionState: Boolean) = Unit
        override fun close() { closed = true }
    }

    private class LoopbackPeer : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            .apply { soTimeout = 15_000 }
        val port: Int get() = server.localPort
        val accepted = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        @Volatile private var peer: Socket? = null
        private val worker = thread(isDaemon = true, name = "device-tcp-deadline-peer") {
            try {
                server.accept().use {
                    peer = it
                    it.soTimeout = 15_000
                    accepted.complete(Unit)
                    try { check(it.getInputStream().read() == -1) }
                    catch (_: SocketException) { /* Reset also proves local socket closure. */ }
                    closed.complete(Unit)
                }
            } catch (failure: Throwable) {
                accepted.completeExceptionally(failure)
                closed.completeExceptionally(failure)
            }
        }
        override fun close() {
            peer?.close()
            server.close()
            worker.join(5_000)
            assertFalse("Loopback peer worker leaked", worker.isAlive)
        }
    }
}
