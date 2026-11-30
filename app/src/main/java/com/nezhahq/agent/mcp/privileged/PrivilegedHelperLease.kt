package com.nezhahq.agent.mcp.privileged

import com.nezhahq.agent.core.mcp.McpBusinessError
import com.nezhahq.agent.core.mcp.McpErrorCode
import com.nezhahq.agent.mcp.transport.HelperFailure
import com.nezhahq.agent.mcp.transport.HelperBackend
import com.nezhahq.agent.mcp.transport.HelperLifecycleOwner
import com.nezhahq.agent.mcp.transport.HelperProcessCleanup
import com.nezhahq.agent.mcp.transport.HelperProcessLease
import com.nezhahq.agent.mcp.transport.HelperProcessResources
import com.nezhahq.agent.mcp.transport.HelperProtocol
import com.nezhahq.agent.mcp.transport.HelperReadGrant
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** One owner captures each remote pipe once. Cleanup never re-enters Process stream getters. */
internal class PrivilegedHelperLease private constructor(
    private val permit: PrivilegedHelperAuthority.Permit,
    internal val program: TrustedHelperProgram,
    private val ticket: HelperProcessCleanup.Ticket
) : HelperProcessLease {
    override val backend = permit.backend
    override val expectedUid = permit.expectedUid
    private val lock = Any()
    private var process: Process? = null
    private var output: InputStream? = null
    private var control: OutputStream? = null
    private var diagnostic: InputStream? = null
    private var registration: AutoCloseable? = null
    private var mutationPin: AutoCloseable? = null
    private var mutationTerminal = false
    private var launchFinished = false
    private var nativeAttempted = false
    private var closed = false
    private var controlClosed = false
    private var outputClosed = false
    private var diagnosticClosed = false
    private var proxyDestroyAttempted = false
    private val cleanupScheduled = AtomicBoolean(false)
    @Volatile internal var acceptedIdentity: HelperProtocol.Hello? = null
        private set
    @Volatile private var groupReconciled = false
    @Volatile internal var needsProbe = false
        private set
    internal val cleanupComplete get() = ticket.released
    internal val canProbe get() = acceptedIdentity != null && !groupReconciled

    // CLEAN covers the fixed Shizuku proxy only after its child has sent a verified HELLO. It
    // cannot cover a pending su that has no marker yet, or the local su wrapper outside that group.
    private fun proofCoversBundle() = backend == HelperBackend.SHIZUKU &&
        acceptedIdentity != null && groupReconciled

    override val stdout: InputStream get() = output ?: throw unavailable()
    override val stderr: InputStream get() = diagnostic ?: throw unavailable()
    override val stdin = object : OutputStream() {
        private fun ready(): OutputStream {
            permit.requireFast()
            synchronized(lock) { if (closed) throw unavailable() }
            return control ?: throw unavailable()
        }
        override fun write(value: Int) = ready().write(value)
        override fun write(bytes: ByteArray, offset: Int, length: Int) = ready().write(bytes, offset, length)
        override fun flush() = ready().flush()
        // Lease owns the raw control pipe. Never block the caller on a buffered writer's monitor.
        override fun close() = this@PrivilegedHelperLease.close()
    }

    override fun acceptIdentity(hello: HelperProtocol.Hello) {
        try {
            permit.requireLive()
            if (hello.uid != expectedUid || hello.effectiveUid != expectedUid || hello.pid <= 1 ||
                hello.sessionId != hello.pid || hello.startTimeTicks <= 0) throw unavailable()
            synchronized(lock) {
                if (closed || acceptedIdentity != null) throw unavailable()
                acceptedIdentity = hello
            }
            permit.requireLive()
        } catch (failure: Throwable) {
            permit.rejectRoot()
            throw failure
        }
    }

    override fun beforeRequest() = permit.requireLive()
    override fun retainMutationPin(pin: AutoCloseable) = synchronized(lock) {
        if (closed || mutationPin != null || !program.spec.scopedMutation || acceptedIdentity?.verified(
                program.spec.nonce, expectedUid, HelperProtocol.SCOPED_MUTATION_VERSION) != true) throw unavailable()
        mutationPin = pin
    }
    override fun finishMutationProtocol() {
        synchronized(lock) {
            if (mutationPin == null) return
            mutationTerminal = true
        }
        if (cleanupScheduled.get()) ticket.retryRetained()
    }
    override fun requireReadGrant() = permit.requireFast()
    override fun observeReadRevocation(listener: () -> Unit) = permit.register(listener)
    override fun retainReadGrant(): HelperReadGrant {
        val captured = permit.fork()
        return object : HelperReadGrant {
            override fun requireLive() = captured.requireLive()
            override fun close() = captured.close()
        }
    }

    override fun close() {
        val finished = synchronized(lock) {
            if (closed) return
            closed = true
            launchFinished
        }
        registration?.close()
        if (acceptedIdentity == null && finished && process != null) permit.rejectRoot()
        permit.close()
        if (finished) scheduleCleanup()
    }

    private fun finishLaunch() {
        val revoke = synchronized(lock) { launchFinished = true; closed }
        if (revoke) scheduleCleanup()
    }

    private fun scheduleCleanup() {
        if (!cleanupScheduled.compareAndSet(false, true)) return
        needsProbe = canProbe
        PrivilegedHelperReconciler.retain(this)
        ticket.scheduleUntil {
            // Only captured pipes are retried. Successful closes are not repeated and no Process
            // getter is re-entered (a Shizuku getter can allocate another remote relay/PFD).
            if (!controlClosed) controlClosed = runCatching { control?.close() }.isSuccess
            if (!outputClosed) outputClosed = runCatching { output?.close() }.isSuccess
            if (!diagnosticClosed) diagnosticClosed = runCatching { diagnostic?.close() }.isSuccess
            // Original control EOF keeps the existing UID/session cleanup policy. Before any
            // accepted identity/payload, a missing control channel still permits proxy destroy.
            if (!proxyDestroyAttempted && control == null && acceptedIdentity == null) {
                proxyDestroyAttempted = true
                runCatching { process?.destroy() }
            }
            val owned = process
            var knownExited = owned == null && !nativeAttempted
            if (owned != null) {
                val until = System.nanoTime() + TimeUnitMillis.CLEANUP_WAIT * 1_000_000
                do {
                    knownExited = try { owned.exitValue(); control != null }
                        catch (_: IllegalThreadStateException) { false }
                        catch (_: Exception) { false }
                    if (knownExited || proofCoversBundle()) break
                    Thread.sleep(10)
                } while (System.nanoTime() < until)
            }
            // The owned Process is a proxy (or the local su client). Its exit alone cannot retire
            // a pending ALLOW in the independently running helper's control pipe.
            val mutationsFinished = synchronized(lock) { mutationPin == null || mutationTerminal || groupReconciled }
            val retired = (knownExited || proofCoversBundle()) && mutationsFinished
            val complete = controlClosed && outputClosed && diagnosticClosed && retired
            needsProbe = !retired && canProbe
            if (complete) {
                // No writer can still publish the stage. Its local journal handles cleanup failures.
                val pin = synchronized(lock) { mutationPin.also { mutationPin = null } }
                try { pin?.close() } catch (_: Exception) {
                    // The local journal retains an unresolved stage and the pin releases its descriptors.
                } finally { PrivilegedHelperReconciler.release(this) }
            }
            complete
        }
    }

    internal fun reconciled() {
        if (acceptedIdentity == null) return
        groupReconciled = true
        needsProbe = false
        ticket.retryRetained()
    }

    /** Recheck an already-owned local su only; never launch native work to prove its exit. */
    internal fun retryLocalExitCheck() {
        if (backend == HelperBackend.ROOT && cleanupScheduled.get()) ticket.retryRetained()
    }

    companion object {
        fun start(
            permit: PrivilegedHelperAuthority.Permit,
            program: TrustedHelperProgram,
            cleanup: HelperProcessCleanup = HelperProcessResources.cleanup,
            owner: HelperLifecycleOwner? = null,
            launch: () -> Process
        ): PrivilegedHelperLease {
            val ticket = cleanup.tryAcquire(owner) ?: run {
                permit.close()
                throw HelperFailure(McpBusinessError(McpErrorCode.BUSY, "MCP helper process cleanup capacity is busy"))
            }
            val lease = PrivilegedHelperLease(permit, program, ticket)
            var attempted = false
            try {
                lease.registration = permit.register(lease::close)
                permit.requireLive()
                attempted = true
                lease.nativeAttempted = true
                lease.process = launch()
                permit.requireLive()
                // Remote getErrorStream creates a fresh relay/PFD on every call in SDK 13.1.5.
                lease.control = lease.process!!.outputStream
                permit.requireFast()
                lease.output = lease.process!!.inputStream
                permit.requireFast()
                lease.diagnostic = lease.process!!.errorStream
                permit.requireLive()
                lease.finishLaunch()
                permit.requireFast()
                return lease
            } catch (failure: Throwable) {
                if (failure is PrivilegedLaunchNotStarted && lease.process == null) lease.nativeAttempted = false
                if (attempted) permit.rejectRoot()
                lease.close()
                lease.finishLaunch()
                throw failure
            }
        }

        private fun unavailable() = PrivilegedHelperAuthority.unavailable()
    }

    private object TimeUnitMillis { const val CLEANUP_WAIT = 500L }
}
