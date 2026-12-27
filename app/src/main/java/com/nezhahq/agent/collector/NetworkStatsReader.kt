package com.nezhahq.agent.collector

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Binder can block long after cancellation. Keep a single process-wide slot occupied until the
 * physical call exits. Runtime shutdown and subsequent samples never join or queue behind it.
 */
internal class NetworkStatsReader(private val timeoutMillis: Long = 500L) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean()

    suspend fun read(
        networkTypes: IntArray,
        hasAccess: () -> Boolean,
        query: (Int) -> TrafficSnapshot?
    ): TrafficCounters? {
        currentCoroutineContext().ensureActive()
        if (!busy.compareAndSet(false, true)) return null
        val request = scope.async {
            if (!hasAccess()) return@async null
            val context = currentCoroutineContext()
            networkStatsCounters(networkTypes) { type ->
                context.ensureActive()
                query(type)
            }
        }
        request.invokeOnCompletion { busy.set(false) }
        return try {
            withTimeoutOrNull(timeoutMillis) { request.await() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            request.cancel()
        }
    }
}
