package com.nezhahq.agent.executor

import com.nezhahq.agent.util.CapturedProcess
import com.nezhahq.agent.util.ShellCommandResult
import java.io.IOException

/** A terminal's original backend and a single immutable cleanup target, never a command executor. */
internal class TerminalPrivilege(
    process: Process,
    val type: String,
    private val expectedUid: Int,
    private val authorized: () -> Boolean,
    private val signal: suspend (TerminalIdentity, String, Long) -> ShellCommandResult,
    private val released: (TerminalPrivilege) -> Unit
) {
    val process: CapturedProcess = CapturedProcess.capture(process)
    private val lock = Any()
    private var identity: TerminalIdentity? = null
    private var revoked = false
    private var onRevoked: (() -> Unit)? = null

    fun requireAuthorized() {
        if (synchronized(lock) { revoked } || !authorized()) throw IOException("Terminal authorization was revoked")
    }

    fun bind(target: TerminalIdentity) = synchronized(lock) {
        check(target.uid == expectedUid) { "Terminal backend UID does not match" }
        check(identity == null) { "Terminal cleanup identity is already bound" }
        identity = target
    }

    /** Mark the gate closed under RootShell's lifecycle lock; run notifications outside that lock. */
    fun revoke(): () -> Unit = synchronized(lock) {
        val callback = if (revoked) null else onRevoked
        revoked = true
        { callback?.invoke(); Unit }
    }

    fun onRevoked(callback: () -> Unit) {
        val notify = synchronized(lock) {
            onRevoked = callback
            if (!authorized()) revoked = true
            revoked
        }
        if (notify) callback()
    }

    suspend fun interrupt(timeout: Long): ShellCommandResult {
        requireAuthorized()
        return signal(target(), "INT", timeout)
    }

    // No caller-supplied PID, signal, script or replacement backend is accepted after revocation.
    suspend fun terminate(timeout: Long): ShellCommandResult = signal(target(), "KILL", timeout)

    private fun target(): TerminalIdentity = synchronized(lock) {
        identity ?: throw IOException("Terminal cleanup identity has not been verified")
    }

    fun release() {
        synchronized(lock) { revoked = true; onRevoked = null }
        released(this)
    }
}
