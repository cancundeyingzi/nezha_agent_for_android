package com.nezhahq.agent

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertFalse

internal class LoopbackHttpServer(respond: (Socket) -> Unit) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5_000 }
    val url = "http://127.0.0.1:${server.localPort}/probe"
    val received = CompletableDeferred<Unit>()
    @Volatile private var peer: Socket? = null
    @Volatile private var failure: Throwable? = null
    private val worker = thread(isDaemon = true, name = "loopback-test-server") {
        try {
            server.accept().use { socket ->
                peer = socket
                socket.soTimeout = 5_000
                val reader = socket.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) Unit
                received.complete(Unit)
                respond(socket)
            }
        } catch (error: Throwable) {
            failure = error
            received.completeExceptionally(error)
        }
    }

    fun assertNoFailure() { failure?.let { throw AssertionError("loopback server failed", it) } }

    override fun close() {
        peer?.close()
        server.close()
        worker.join(5_000)
        assertFalse("server thread leaked", worker.isAlive)
    }
}
