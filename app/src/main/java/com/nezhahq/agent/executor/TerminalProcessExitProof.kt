package com.nezhahq.agent.executor

import android.os.Build
import android.system.Os
import com.nezhahq.agent.mcp.helper.HelperSessionIdentity
import com.nezhahq.agent.mcp.transport.Api23ChildReaper
import com.nezhahq.agent.mcp.transport.ApplicationProcessExitProof
import com.nezhahq.agent.mcp.transport.ApplicationProcessIdentity
import com.nezhahq.agent.util.ShellSession
import java.io.FileInputStream

internal interface TerminalProcessExitProof {
    fun bind(identity: TerminalIdentity)
    fun confirmExited(): Boolean
}

/** Adapt the existing original-child proof; a READY string alone cannot transfer child ownership. */
internal class DetachedTerminalExitProof(
    private val child: ApplicationProcessExitProof,
    private val observe: (Int) -> ApplicationProcessIdentity
) : TerminalProcessExitProof {
    override fun bind(identity: TerminalIdentity) {
        val current = observe(identity.pid)
        check(current.uid == identity.uid && current.stat.pid == identity.pid &&
            current.stat.processGroupId == identity.group && current.stat.sessionId == identity.session &&
            current.stat.startTimeTicks == identity.started && current.stat.isLive) {
            "Terminal identity does not match its original child"
        }
        check(child.prepareForRequest(current)) { "Terminal child exit ownership could not be transferred" }
    }

    override fun confirmExited(): Boolean = child.confirmExited()
}

internal fun captureTerminalExitProof(process: Process, type: String): TerminalProcessExitProof? {
    if (Build.VERSION.SDK_INT != 23 || type != "sh") return null
    try {
        // The idle shell has not executed setsid yet. Preflight and capture its original Java
        // Process before bootstrap, while cancellation still has ordinary ProcessManager cleanup.
        val child = Api23ChildReaper.prepare(Os.getuid()).capture(process)
        return DetachedTerminalExitProof(child) { pid ->
            val stat = FileInputStream("/proc/$pid/stat").use {
                HelperSessionIdentity.readSnapshot(it, pid) ?: error("Unreadable terminal identity")
            }
            ApplicationProcessIdentity(Os.stat("/proc/$pid").st_uid, stat)
        }
    } catch (failure: Exception) {
        ShellSession.destroyProcess(process)
        throw failure
    }
}
