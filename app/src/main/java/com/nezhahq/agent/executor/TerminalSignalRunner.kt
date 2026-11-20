package com.nezhahq.agent.executor

import com.nezhahq.agent.mcp.transport.HelperBlockingPool
import com.nezhahq.agent.mcp.transport.HelperDeadline
import com.nezhahq.agent.mcp.transport.HelperProcessCleanup
import com.nezhahq.agent.util.ShellCommandResult
import com.nezhahq.agent.util.readProcessOutput
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Bounds native launch, Binder and pipe work together, including a launcher that ignores cancel. */
internal object TerminalSignalRunner {
    private val workers = HelperBlockingPool("terminal-signal", 2)
    private val cleanup = HelperProcessCleanup(capacity = 2)
    internal val retainedHelpers: Int get() = cleanup.retainedProcesses

    suspend fun run(timeout: Long, command: String, launch: () -> Process): ShellCommandResult {
        val deadline = HelperDeadline.afterMillis(timeout)
        val ticket = cleanup.tryAcquire() ?: throw IOException("Terminal cleanup helpers are still retained")
        val owner = SignalOwner(ticket)
        try {
            return withTimeoutOrNull(timeout) {
                val result = workers.run signalWork@ {
                    if (!owner.start()) return@signalWork ShellCommandResult(timedOut = true)
                    try {
                        val process = launch()
                        if (!owner.attach(process) || deadline.remainingMillis == 0L) ShellCommandResult(timedOut = true)
                        else {
                            process.outputStream.apply {
                                write("$command\nexit\n".toByteArray(Charsets.UTF_8))
                                flush()
                            }
                            val output = readProcessOutput(process.inputStream, 4 * 1024)
                            ShellCommandResult(output.output, process.waitFor(), outputComplete = output.complete,
                                truncated = output.truncated)
                        }
                    } finally {
                        owner.finish()
                    }
                }
                while (!ticket.released) delay(10)
                result
            } ?: ShellCommandResult(timedOut = true)
        } finally {
            // Scheduling is nonblocking. Native destroy never runs on the timeout scheduler.
            owner.cancel()
        }
    }

    /** The ticket is released only after BOTH the native worker and process cleanup finish. */
    private class SignalOwner(private val ticket: HelperProcessCleanup.Ticket) {
        private val lock = Any()
        private var started = false
        private var cancelled = false
        private var workerFinished = false
        private var process: Process? = null
        // Accessed only by the ticket's serialized cleanup attempts.
        private var processClosed = false

        fun start(): Boolean = synchronized(lock) {
            if (cancelled) false else { started = true; true }
        }

        fun attach(value: Process): Boolean {
            val accepted = synchronized(lock) { process = value; !cancelled }
            if (!accepted) scheduleCleanup(value)
            return accepted
        }

        fun finish() {
            val captured = synchronized(lock) { workerFinished = true; process }
            if (captured == null) ticket.releaseUnused() else {
                scheduleCleanup(captured)
                ticket.retryRetained()
            }
        }

        fun cancel() {
            val captured = synchronized(lock) {
                cancelled = true
                if (!started) ticket.releaseUnused()
                process
            }
            if (captured != null) scheduleCleanup(captured)
        }

        private fun scheduleCleanup(captured: Process) {
            ticket.scheduleUntil {
                if (!processClosed) {
                    captured.destroy()
                    captured.outputStream.close()
                    captured.inputStream.close()
                    captured.errorStream.close()
                    // Unknown exit retains the ticket and can be retried by the next acquisition.
                    captured.exitValue()
                    processClosed = true
                }
                synchronized(lock) { workerFinished }
            }
        }
    }
}
