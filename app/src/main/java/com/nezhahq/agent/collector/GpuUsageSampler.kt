package com.nezhahq.agent.collector

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** The Runtime owns one sampler so optional GPU work does not delay a state report. */
internal class GpuUsageSampler(
    private val collect: suspend (Boolean) -> List<Double>,
    private val nowMillis: () -> Long,
    private val intervalMillis: Long
) {
    private data class Sample(val privileged: Boolean, val usages: List<Double>, val at: Long)

    @Volatile private var latest: Sample? = null

    suspend fun run(isPrivileged: () -> Boolean) {
        while (currentCoroutineContext().isActive) {
            val privileged = isPrivileged()
            if (latest?.privileged != privileged) latest = null
            val usages = try {
                collect(privileged)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            if (usages.isNotEmpty() && usages.all(Double::isFinite)) {
                latest = Sample(privileged, usages, nowMillis())
            }
            delay(intervalMillis)
        }
    }

    fun recent(privileged: Boolean): List<Double> = latest
        ?.takeIf { it.privileged == privileged && nowMillis() - it.at in 0..MAX_AGE_MILLIS }
        ?.usages.orEmpty()

    private companion object {
        const val MAX_AGE_MILLIS = 10_000L
    }
}
