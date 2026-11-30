package com.nezhahq.agent.executor

import android.content.Context
import android.os.Environment
import com.nezhahq.agent.util.RootShell
import com.nezhahq.agent.util.ShellCommandResult
import com.nezhahq.agent.util.ShellSession
import com.nezhahq.agent.util.CapturedProcess
import com.nezhahq.agent.util.executeIsolatedShellCommand
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

// The deadline includes app_process cold startup and up to one second to confirm group exit.
internal const val TERMINAL_SIGNAL_TIMEOUT_MS = 5_000L

internal interface TerminalShell {
    val type: String
    suspend fun run(output: suspend (ByteArray) -> Unit)
    suspend fun execute(command: String): Int
    suspend fun interrupt(): Boolean
    suspend fun close()
    fun setRetirementHandler(close: suspend () -> Unit) = Unit
}

internal class ProcessTerminalShell(
    process: Process,
    override val type: String,
    private val signal: suspend (TerminalIdentity, String, Long) -> ShellCommandResult,
    private val closeProcess: () -> Unit = process::destroy,
    private val protocol: TerminalProtocol = TerminalProtocol(),
    private val launchCommand: String,
    private val privilege: TerminalPrivilege? = null,
    private val exitProof: TerminalProcessExitProof? = captureTerminalExitProof(process, type)
) : TerminalShell {
    private val process = CapturedProcess.capture(process)
    private val ready = CompletableDeferred<TerminalIdentity>()
    private val lock = Any()
    private val commandMutex = Mutex()
    private val closeMutex = Mutex()
    private var state = State.OPEN
    private var runStarted = false
    private var proxyClosed = false
    private var groupTerminated = false
    private var sequence = 0L
    private var pending: Command? = null
    @Volatile private var identity: TerminalIdentity? = null

    init {
        setRetirementHandler { close() }
    }

    override fun setRetirementHandler(close: suspend () -> Unit) {
        privilege?.onRevoked {
            cleanupScope.launch { runCatching { close() } }
        }
    }

    override suspend fun run(output: suspend (ByteArray) -> Unit) = withContext(Dispatchers.IO) {
        try {
            synchronized(lock) {
                check(state == State.OPEN) { "Terminal is closing" }
                privilege?.requireAuthorized()
                runStarted = true
            }
            process.outputStream.apply {
                write((launchCommand + "\n" + protocol.bootstrap() + "\n").toByteArray(Charsets.UTF_8))
                flush()
            }
            val buffer = ByteArray(4096)
            while (true) {
                if (identity != null) currentCoroutineContext().ensureActive()
                val count = process.inputStream.read(buffer)
                if (count < 0) break
                for (event in protocol.accept(buffer, count)) {
                    when (event) {
                        is TerminalOutput.Ready -> {
                            check(identity == null) { "Duplicate terminal identity" }
                            identity = event.identity
                            exitProof?.bind(event.identity)
                            privilege?.bind(event.identity)
                            ready.complete(event.identity)
                        }
                        is TerminalOutput.Bytes -> if (identity != null) output(event.value)
                        is TerminalOutput.Complete -> synchronized(lock) {
                            pending?.takeIf { it.id == event.commandId }?.completion?.complete(event.exit)
                        }
                    }
                }
            }
        } finally {
            val failure = if (synchronized(lock) { state != State.OPEN }) CancellationException("Terminal closing")
                else IOException("Shell session ended")
            ready.completeExceptionally(failure)
            synchronized(lock) {
                if (state == State.OPEN) state = State.CLOSING
                pending?.completion?.completeExceptionally(failure)
            }
        }
    }

    override suspend fun execute(command: String): Int {
        // A long-running old command must not make newly revoked work wait for its mutex.
        privilege?.requireAuthorized()
        synchronized(lock) { check(state == State.OPEN) { "Terminal is closing" } }
        return commandMutex.withLock {
            privilege?.requireAuthorized()
            withTimeout(5_000) { ready.await() }
            val entry = synchronized(lock) {
                check(state == State.OPEN) { "Terminal is closing" }
                privilege?.requireAuthorized()
                Command(++sequence).also { pending = it }
            }
            try {
                withContext(Dispatchers.IO) {
                    privilege?.requireAuthorized()
                    process.outputStream.write(protocol.command(entry.id, command).toByteArray(Charsets.UTF_8))
                    process.outputStream.flush()
                }
                entry.completion.await()
            } finally {
                synchronized(lock) { if (pending === entry) pending = null }
            }
        }
    }

    override suspend fun interrupt(): Boolean {
        privilege?.requireAuthorized()
        val target = synchronized(lock) {
            if (pending?.completion?.isCompleted != false) return false
            identity
        } ?: return false
        val result = signal(target, "INT", TERMINAL_SIGNAL_TIMEOUT_MS)
        if (!result.successful) throw IOException("Terminal interrupt could not be delivered")
        return true
    }

    override suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        closeMutex.withLock {
            val started = synchronized(lock) {
                if (state == State.CLOSED) return@withLock
                state = State.CLOSING
                runStarted
            }
            val failures = mutableListOf<Throwable>()
            try {
                if (!groupTerminated) {
                    val target = identity ?: if (started) {
                        withTimeoutOrNull(1_000) { runCatching { ready.await() }.getOrNull() }
                    } else null
                    if (target != null) {
                        val result = terminateGroup(target)
                        if (!result.successful) throw IOException("Terminal process group cleanup is unconfirmed")
                    } else if (started && !exited()) {
                        throw IOException("Terminal startup has not established an exit proof")
                    }
                    groupTerminated = true
                }
                if (!proxyClosed) {
                    closeProcess()
                    proxyClosed = true
                }
            } catch (failure: Exception) {
                failures += failure
            }
            // Keep the leader and its pipes alive until the captured group has been verified dead.
            // Closing stdin on a failed signal can remove the leader and make a retry unverifiable.
            if (groupTerminated) {
                try { process.closeStreams() } catch (failure: Exception) { failures += failure }
            }
            if (proxyClosed && !(groupTerminated && identity != null && type == "shizuku")) {
                val terminated = withTimeoutOrNull(750) {
                    while (!exited()) delay(10)
                    true
                } == true
                if (!terminated) failures += IOException("Terminal launcher has not exited")
            }
            val cancellation = CancellationException("Terminal closing")
            ready.completeExceptionally(cancellation)
            synchronized(lock) { pending?.completion?.cancel(cancellation) }
            failures.firstOrNull()?.let { first ->
                failures.drop(1).filter { it !== first }.forEach(first::addSuppressed)
                throw TerminalShutdownPendingException(first)
            }
            synchronized(lock) { state = State.CLOSED }
            privilege?.release()
        }
    }

    private suspend fun terminateGroup(target: TerminalIdentity): ShellCommandResult {
        if (exitProof == null) return signal(target, "KILL", TERMINAL_SIGNAL_TIMEOUT_MS)
        return coroutineScope {
            val delivery = async(Dispatchers.IO) { signal(target, "KILL", TERMINAL_SIGNAL_TIMEOUT_MS) }
            // Android 6 ProcessManager waits only for children in its own group. Reap the
            // verified detached child while the signal helper waits for the group to disappear.
            // A zombie, unreadable /proc or failed native wait never counts as exit here.
            while (!delivery.isCompleted) {
                runCatching { exitProof.confirmExited() }
                delay(10)
            }
            delivery.await()
        }
    }

    private fun exited(): Boolean = try {
        exitProof?.confirmExited() ?: kotlin.run { process.exitValue(); true }
    } catch (_: Exception) {
        false
    }

    private class Command(val id: Long, val completion: CompletableDeferred<Int> = CompletableDeferred())
    private enum class State { OPEN, CLOSING, CLOSED }

    private companion object {
        val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

internal class TerminalShutdownPendingException(cause: Throwable? = null) :
    IOException("Terminal process cleanup is incomplete", cause)

internal suspend fun openAndroidTerminal(context: Context): TerminalShell = withContext(Dispatchers.IO) {
    val apk = context.applicationInfo.sourceDir
    val privileged = RootShell.startTerminalShell(Environment.getExternalStorageDirectory(), apk)
    if (privileged != null) {
        ProcessTerminalShell(privileged.process, privileged.type,
            signal = { _, name, timeout ->
                if (name == "KILL") privileged.terminate(timeout) else privileged.interrupt(timeout)
            },
            launchCommand = terminalLaunchCommand(apk), privilege = privileged)
    } else {
        val process = ProcessBuilder("/system/bin/sh").directory(context.filesDir).redirectErrorStream(true).start()
        ProcessTerminalShell(process, "sh", signal = { identity, name, timeout ->
            runOrdinaryTerminalSignal(terminalSignalScript(identity, name, apk), timeout)
        }, launchCommand = terminalLaunchCommand(apk))
    }
}

internal suspend fun runOrdinaryTerminalSignal(command: String, timeout: Long): ShellCommandResult = withContext(Dispatchers.IO) {
    val process = ProcessBuilder("/system/bin/sh").redirectErrorStream(true).start()
    executeIsolatedShellCommand(process, command, timeout, { ShellSession.destroyProcess(process) })
}
