package com.nezhahq.agent.mcp.transport

import com.nezhahq.agent.core.mcp.McpBusinessError
import com.nezhahq.agent.core.mcp.McpErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import proto.Nezha.TaskResult
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resumeWithException

enum class HelperBackend { APPLICATION, ROOT, SHIZUKU }

/** Only program-generated nonce/lifetime and trusted local installation paths reach launch argv. */
data class HelperLaunchSpec(val nonce: ByteArray, val lifetimeMillis: Int, val scopedDownload: Boolean = false,
                           val scopedMutation: Boolean = false) {
    init { require(!scopedDownload || !scopedMutation) }
}

/**
 * DEV06 implements this boundary for an explicitly selected high privilege backend. No fallback.
 * launch must be cancellable; a process obtained after cancellation must be revoked by its owner.
 */
interface HelperLauncher {
    val backend: HelperBackend
    suspend fun launch(spec: HelperLaunchSpec): HelperProcessLease
}

/**
 * The lease owns all three pipes and the launch/authorization registration. revoke/close are
 * idempotent, bounded and must terminate the live verified group, then close pipes/revoke callbacks.
 * A normally exited helper already cleaned its group; do not signal a cached, reusable integer PID.
 * Merely destroying an su/Binder wrapper does not implement this contract. Before verification,
 * no user request has been sent and only the helper itself may exist.
 */
interface HelperProcessLease : AutoCloseable {
    val backend: HelperBackend
    val expectedUid: Int
    val stdout: InputStream
    val stdin: OutputStream
    val stderr: InputStream
    fun acceptIdentity(hello: HelperProtocol.Hello)
    /** Runs in the same deadline-bounded protocol worker as the first REQUEST write. */
    fun beforeRequest() = Unit
    /** A high-UID read can publish buffered data only while the captured permission is live. */
    fun requireReadGrant(): Unit = throw ProtocolFailure()
    fun observeReadRevocation(listener: () -> Unit): AutoCloseable = throw ProtocolFailure()
    fun retainReadGrant(): HelperReadGrant = throw ProtocolFailure()
    /** On success the lease owns this resource through proven exit, including cancelled pipe IO. */
    fun retainMutationPin(pin: AutoCloseable): Unit = throw ProtocolFailure()
    /** The authenticated v4 child has sent its terminal and cannot perform another namespace mutation. */
    fun finishMutationProtocol() = Unit
    override fun close()
}

interface HelperReadGrant : AutoCloseable {
    fun requireLive()
}

class HelperFailure(val error: McpBusinessError) : Exception(error.message)

/** The caller owns this through final send or discard, including queued results. */
class OwnedMcpResult(val result: TaskResult, reservation: AutoCloseable) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val reservation = reservation
    override fun close() {
        if (closed.compareAndSet(false, true)) runCatching { reservation.close() }
    }
}

/** Monotonic deadline. Never use wall-clock time or Process.pid()/API-26 Process methods. */
class HelperDeadline private constructor(
    private val startedNanos: Long,
    private val durationMillis: Long,
    private val nanoTime: () -> Long
) {
    val elapsedMillis: Long get() = ((nanoTime() - startedNanos).coerceAtLeast(0) / 1_000_000)
    val remainingMillis: Long get() = (durationMillis - elapsedMillis).coerceAtLeast(0)

    fun limitedTo(millis: Long): HelperDeadline =
        afterMillis(minOf(remainingMillis, millis), nanoTime)

    companion object {
        fun afterMillis(millis: Long, nanoTime: () -> Long = System::nanoTime): HelperDeadline {
            require(millis in 0..HelperProtocol.MAX_LIFETIME_MILLIS.toLong())
            return HelperDeadline(nanoTime(), millis, nanoTime)
        }
    }
}

/**
 * Cancellable bridge for native pipe IO. Cancellation releases the coroutine immediately; its
 * enclosing owner must close the process lease to unblock native IO. Both workers and queue are
 * fixed-size, so even a broken remote pipe cannot create an unbounded thread/queue backlog.
 */
internal class HelperBlockingPool(name: String, workers: Int) {
    private val sequence = AtomicInteger()
    private val executor = ThreadPoolExecutor(
        workers, workers, 30, TimeUnit.SECONDS, ArrayBlockingQueue(workers),
        ThreadFactory { runnable -> Thread(runnable, "$name-${sequence.incrementAndGet()}").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun <T> run(
        owner: HelperLifecycleOwner? = null,
        abandoned: (T) -> Unit = {},
        block: () -> T
    ): T =
        suspendCancellableCoroutine { continuation ->
            val activity = owner?.registerActivity {
                continuation.cancel(CancellationException("MCP helper runtime is closing"))
            }
            val task = Runnable {
                if (activity?.start() == false) return@Runnable
                try {
                    if (!continuation.isActive) return@Runnable
                    try {
                        val result = block()
                        continuation.resume(result) { runCatching { abandoned(result) } }
                    } catch (failure: Throwable) {
                        continuation.resumeWithException(failure)
                    }
                } finally {
                    activity?.finish()
                }
            }
            continuation.invokeOnCancellation {
                activity?.discardQueued()
                executor.remove(task)
            }
            try {
                executor.execute(task)
                if (!continuation.isActive) {
                    activity?.discardQueued()
                    executor.remove(task)
                }
            } catch (_: RejectedExecutionException) {
                activity?.finish()
                continuation.resumeWithException(busy())
            }
        }

    fun discard(owner: HelperLifecycleOwner? = null, block: () -> Unit) {
        val activity = owner?.registerActivity()
        try {
            executor.execute {
                if (activity?.start() == false) return@execute
                try { block() } catch (_: Exception) { /* No sensitive logs. */ }
                finally { activity?.finish() }
            }
        } catch (_: RejectedExecutionException) {
            activity?.finish()
            throw busy()
        }
    }

    private fun busy() = HelperFailure(McpBusinessError(McpErrorCode.BUSY, "MCP helper IO workers are busy"))
}

internal object HelperIoPools {
    val launch = HelperBlockingPool("mcp-helper-launch", 2)
    val protocol = HelperBlockingPool("mcp-helper-protocol", 4)
    val diagnostic = HelperBlockingPool("mcp-helper-diagnostic", 4)
}
