package com.nezhahq.agent.util

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Queueing, platform DNS and connect share one monotonic budget. Native DNS may ignore interrupts;
 * it remains charged to a fixed worker until it returns, while the cancelled caller leaves at once.
 */
internal class TcpConnector(
    private val resolve: (String) -> InetAddress = InetAddress::getByName,
    private val createSocket: () -> Socket = ::Socket,
    private val nanoTime: () -> Long = System::nanoTime,
    private val dnsPool: TcpBlockingPool = TcpConnectionPools.dns,
    private val connectPool: TcpBlockingPool = TcpConnectionPools.connect
) {
    suspend fun connect(host: String, port: Int, timeoutMillis: Long): Socket {
        require(timeoutMillis in 1..Int.MAX_VALUE.toLong())
        val started = nanoTime()
        val budgetNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        fun remainingMillis(): Int {
            val remaining = budgetNanos - (nanoTime() - started)
            if (remaining <= 0) throw deadlineExceeded()
            // Round up: Socket.connect treats zero as an unlimited timeout.
            return ((remaining - 1) / 1_000_000 + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        var candidate: Socket? = null
        try {
            val connected = withTimeoutOrNull(timeoutMillis) {
                val address = dnsPool.run {
                    remainingMillis()
                    resolve(host.removeSurrounding("[", "]"))
                }
                remainingMillis()
                currentCoroutineContext().ensureActive()
                val socket = createSocket()
                candidate = socket
                connectPool.run(onCancellation = { socket.closeQuietly() }, abandoned = { it.closeQuietly() }) {
                    socket.connect(InetSocketAddress(address, port), remainingMillis())
                    remainingMillis()
                    socket
                }
            } ?: throw deadlineExceeded()
            currentCoroutineContext().ensureActive()
            return connected
        } catch (failure: Throwable) {
            candidate?.closeQuietly()
            throw failure
        }
    }

    private fun deadlineExceeded() = SocketTimeoutException("TCP connection total deadline exceeded")

    companion object {
        val shared = TcpConnector()
    }
}

/** Independent workers: blocked native IO is never a child job that runtime shutdown must join. */
internal class TcpBlockingPool(name: String, workers: Int, queueCapacity: Int = workers) {
    private val sequence = AtomicInteger()
    private val executor = ThreadPoolExecutor(
        workers, workers, 30, TimeUnit.SECONDS, ArrayBlockingQueue(queueCapacity),
        ThreadFactory { task -> Thread(task, "$name-${sequence.incrementAndGet()}").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun <T> run(
        onCancellation: () -> Unit = {},
        abandoned: (T) -> Unit = {},
        block: () -> T
    ): T = suspendCancellableCoroutine { continuation ->
        val task = Runnable {
            if (!continuation.isActive) return@Runnable
            try {
                val value = block()
                continuation.resume(value) { runCatching { abandoned(value) } }
            } catch (failure: Throwable) {
                continuation.resumeWithException(failure)
            }
        }
        continuation.invokeOnCancellation {
            runCatching(onCancellation)
            executor.remove(task)
        }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        try {
            executor.execute(task)
            // Cancellation can race submission after its removal callback already ran.
            if (!continuation.isActive) executor.remove(task)
        } catch (_: RejectedExecutionException) {
            continuation.resumeWithException(IOException("TCP connection workers are busy"))
        }
    }
}

/** One set for the entire application process, never recreated with AgentRuntime/configuration. */
private object TcpConnectionPools {
    val dns = TcpBlockingPool("agent-tcp-dns", workers = 4, queueCapacity = 8)
    val connect = TcpBlockingPool("agent-tcp-connect", workers = 8, queueCapacity = 16)
}

private fun Socket.closeQuietly() {
    try { close() } catch (_: Exception) { }
}
