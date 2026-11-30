package com.nezhahq.agent.mcp.transport

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Collections

/**
 * Reserve BEFORE native launch. The ticket outlives cancellation, including a pipe close waiting
 * for a BufferedOutputStream writer lock. At most capacity processes/cleanup tasks can be retained.
 */
internal class HelperProcessCleanup(val capacity: Int = 4) {
    init { require(capacity in 1..4) }
    private val slots = Semaphore(capacity)
    private val active = Collections.newSetFromMap(ConcurrentHashMap<Ticket, Boolean>())
    private val sequence = AtomicInteger()
    private val executor = ThreadPoolExecutor(
        capacity, capacity, 30, TimeUnit.SECONDS, ArrayBlockingQueue(capacity),
        ThreadFactory { task -> Thread(task, "mcp-helper-cleanup-${sequence.incrementAndGet()}").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }
    val retainedProcesses: Int get() = capacity - slots.availablePermits()

    fun tryAcquire(owner: HelperLifecycleOwner? = null): Ticket? {
        if (!slots.tryAcquire()) {
            // A ticket can finish between size() and iteration. Iterate the bounded concurrent set directly.
            for (ticket in active) ticket.retryRetained()
            return null
        }
        val ticket = Ticket(owner)
        active.add(ticket)
        if (owner != null && !owner.retain(ticket)) {
            ticket.releaseUnused()
            return null
        }
        return ticket
    }

    inner class Ticket internal constructor(private val owner: HelperLifecycleOwner?) {
        private val state = AtomicInteger(0) // reserved, scheduled, retained, released
        private val retryRequested = AtomicBoolean(false)
        @Volatile private var cleanup: (() -> Boolean)? = null
        @Volatile private var finished = false
        val released: Boolean get() = finished

        fun releaseUnused() {
            if (state.compareAndSet(0, 3)) release()
        }

        fun schedule(action: () -> Unit) {
            scheduleUntil { action(); true }
        }

        /** Unknown remote exit keeps its process slot. A later trusted probe may retry it. */
        fun scheduleUntil(action: () -> Boolean) {
            if (!state.compareAndSet(0, 1)) return
            cleanup = action
            submit()
        }

        fun retryRetained() {
            retryRequested.set(true)
            if (state.compareAndSet(2, 1)) { retryRequested.set(false); submit() }
        }

        private fun submit() {
            try {
                executor.execute {
                    val complete = try { cleanup?.invoke() == true } catch (_: Exception) { false }
                    if (complete) {
                        cleanup = null
                        state.set(3)
                        release()
                    } else {
                        state.set(2)
                        if (retryRequested.getAndSet(false)) retryRetained()
                    }
                }
            } catch (_: RejectedExecutionException) {
                // There are at most capacity jobs and a capacity-sized queue; normal operation
                // cannot reject. Retain the ticket/action if scheduling nevertheless fails rather
                // than admitting an unlimited number of unclosed processes.
                state.set(2)
            }
        }

        private fun release() {
            active.remove(this)
            slots.release()
            finished = true
            owner?.released(this)
        }
    }
}

internal object HelperProcessResources {
    val cleanup = HelperProcessCleanup()
}
