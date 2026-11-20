package com.nezhahq.agent.util

/** Serializes UI configuration changes, including asynchronous clipboard parsing, on the UI thread. */
internal class ConfigurationOperationGate(private val onBusyChanged: (Boolean) -> Unit) {
    private var current: Lease? = null
    val isBusy: Boolean get() = current != null

    fun tryBegin(): Lease? {
        if (isBusy) return null
        lateinit var lease: Lease
        lease = Lease {
            // Reset can invalidate this lease while a successor already owns the UI gate.
            if (current === lease) {
                current = null
                onBusyChanged(false)
            }
        }
        current = lease
        onBusyChanged(true)
        return lease
    }

    fun invalidate() { current?.close() }

    class Lease internal constructor(private val release: () -> Unit) : AutoCloseable {
        private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            release()
        }
    }
}
