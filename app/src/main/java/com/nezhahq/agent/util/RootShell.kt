package com.nezhahq.agent.util

import android.content.pm.PackageManager
import android.os.IBinder
import com.nezhahq.agent.core.security.PrivilegedAccessController
import com.nezhahq.agent.executor.TerminalPrivilege
import com.nezhahq.agent.executor.TerminalSignalRunner
import com.nezhahq.agent.executor.terminalSignalScript
import com.nezhahq.agent.mcp.privileged.AndroidPrivilegedGateway
import com.nezhahq.agent.mcp.privileged.PrivilegedHelperAuthority
import com.nezhahq.agent.mcp.privileged.PrivilegedHelperReconciler
import com.nezhahq.agent.mcp.privileged.McpRemoteProcess
import com.nezhahq.agent.mcp.privileged.PrivilegedLaunchNotStarted
import moe.shizuku.server.IShizukuService
import java.io.File
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess

/**
 * Process-wide privileged-shell boundary.
 *
 * New su/Shizuku work checks the process-local authorization controller. A terminal retains only
 * its original backend's identity-bound KILL capability after revocation, so old process groups
 * can be retired without reopening general command authorization.
 */
object RootShell {
    private const val RETRY_COOLDOWN_MS = 30_000L
    private const val MARKER_RANDOM_BYTES = 24
    private val markerRandom = SecureRandom()
    private val authorizationLifecycleLock = Any()
    @Volatile private var authorizationEpoch = 0L

    private val managedProcessLock = Any()
    private val managedProcesses = mutableSetOf<ManagedProcess>()
    // These wrappers must outlive revocation until their verified process groups are cleaned up.
    private val terminalProcesses = mutableSetOf<TerminalPrivilege>()
    private val backendPolicy = ShellBackendPolicy()
    internal val mcpAuthority by lazy {
        PrivilegedHelperAuthority(AndroidPrivilegedGateway, backendPolicy,
            onLiveService = PrivilegedHelperReconciler::authorized)
    }

    @Volatile private var persistentShell = newPersistentShell()

    private fun newPersistentShell() = PersistentShell(
        sessionFactory = ::startSession,
        markerFactory = { ShellMarker(newMarkerToken()) },
        retryCooldownMs = RETRY_COOLDOWN_MS,
        onCommandFailure = { _, exception -> logShellCommandFailure(exception) }
    )

    private val accessController = PrivilegedAccessController(
        // RootShell detaches the old epoch's concrete resources under its short lifecycle lock.
        // Their slow cleanup runs only after the controller and MCP permits are already revoked.
        cleanup = {}
    )

    /** Applies the persisted process-level root authorization state. */
    fun configureAuthorization(enabled: Boolean) {
        val authority = mcpAuthority
        val transition = synchronized(authorizationLifecycleLock) {
            if (enabled) {
                if (!accessController.isEnabled()) authorizationEpoch++
                accessController.enable()
                authority.configureDeferred(true) to null
            } else {
                authorizationEpoch++
                accessController.disableAndRevoke()
                val revoke = authority.configureDeferred(false)
                backendPolicy.reset()
                revoke to detachLegacyResources()
            }
        }
        transition.first.invoke()
        transition.second?.close()
    }

    /** Returns whether privileged operations are currently authorized for this process. */
    fun isAuthorized(): Boolean = accessController.isEnabled()

    /** Raw MCP boundary: no merged streams, legacy UID commands, or managed-shell registration. */
    internal fun startMcpSuRaw(
        path: String, command: String, environment: Map<String, String>, directory: String
    ): Process {
        if (!accessController.isEnabled() || !File(path).isAbsolute || !File(path).canExecute()) {
            throw PrivilegedLaunchNotStarted()
        }
        return ProcessBuilder(path, "-c", command).directory(File(directory)).redirectErrorStream(false)
            .apply { environment().apply { clear(); putAll(environment) } }.start()
    }

    internal fun startMcpShizukuRaw(
        binder: IBinder, service: IShizukuService, argv: Array<String>, environment: Array<String>, directory: String
    ): Process {
        if (!accessController.isEnabled() || !binder.isBinderAlive) throw PrivilegedLaunchNotStarted()
        return McpRemoteProcess(service.newProcess(argv, environment, directory))
    }

    /**
     * Executes [command] on the shared session, returning at most 4 MiB of merged stdout/stderr.
     *
     * Every caller is serialized through one long-lived shell, and a command holds it for its whole
     * timeout. That is the right trade for the short `/proc` reads the metrics loop issues twice a
     * second; anything that can run for seconds must use [executeIsolated] instead.
     */
    fun execute(command: String, timeoutMs: Long = DEFAULT_SHELL_TIMEOUT_MS): String {
        if (!accessController.isEnabled()) return ""
        val shell = persistentShell
        if (shell.sessionType() == "shizuku" && !isShizukuAvailable()) {
            closePrivilegedResources(shell)
            return ""
        }
        return shell.execute(command, timeoutMs)
    }

    /**
     * Executes [command] on a dedicated process that no other caller waits behind.
     *
     * Holding the shared session for longer than the dashboard's state-report timeout stalls the
     * metrics stream; the dashboard then tears the connection down, taking with it the very
     * transfer that was holding the shell. A 120-second upload copy made that a certainty, so slow
     * work gets its own process and the metrics loop keeps reporting throughout.
     *
     * Compatibility text interface for diagnostics. Callers deciding whether a filesystem mutation
     * succeeded must use [executeIsolatedResult] and check its exit/output status.
     */
    suspend fun executeIsolated(
        command: String,
        timeoutMs: Long = DEFAULT_SHELL_TIMEOUT_MS
    ): String = executeIsolatedResult(command, timeoutMs).let {
        if (!it.timedOut && it.outputComplete) it.output else ""
    }

    /** [input], when given, is streamed to [command]; see [executeIsolatedShellCommand]. */
    internal suspend fun executeIsolatedResult(
        command: String,
        timeoutMs: Long = DEFAULT_SHELL_TIMEOUT_MS,
        input: File? = null
    ): ShellCommandResult = withContext(Dispatchers.IO) {
        if (!accessController.isEnabled()) return@withContext ShellCommandResult()
        val managed = startManagedShell(workingDirectory = null) ?: return@withContext ShellCommandResult()
        try {
            executeIsolatedShellCommand(managed.process, command, timeoutMs, managed::close, input = input)
        } finally {
            // Covers cancellation before the executor enters its IO context as well.
            managed.close()
        }
    }

    /** Executes [command] and returns its first non-blank output line. */
    fun executeFirstLine(command: String, timeoutMs: Long = DEFAULT_SHELL_TIMEOUT_MS): String? {
        return execute(command, timeoutMs).lineSequence().firstOrNull { it.isNotBlank() }
    }

    /**
     * Starts one independently managed interactive privileged shell.
     *
     * The returned process is tracked so [shutdown] or a later authorization denial can revoke it.
     */
    internal fun startInteractiveShell(workingDirectory: File): ManagedProcess? {
        return startManagedShell(workingDirectory)
    }

    internal fun startTerminalShell(workingDirectory: File, apk: String): TerminalPrivilege? {
        if (!accessController.isEnabled()) return null
        val epoch = authorizationEpoch
        val policyEpoch = backendPolicy.epoch()
        val suPath = AndroidPrivilegedGateway.executableSu()
        val selected = backendPolicy.select(isShizukuAvailable(),
            runCatching { Shizuku.pingBinder() }.getOrDefault(false), suPath != null, policyEpoch) ?: return null
        if (!accessController.isEnabled() || epoch != authorizationEpoch) return null

        var process: CapturedProcess? = null
        try {
            val expectedUid: Int
            val launch: () -> CapturedProcess
            if (selected == ShellBackend.SHIZUKU) {
                val binder = Shizuku.getBinder() ?: return null
                expectedUid = Shizuku.getUid()
                check(expectedUid == 0 || expectedUid == 2000)
                check(Shizuku.getBinder() === binder && binder.isBinderAlive)
                val service = IShizukuService.Stub.asInterface(binder)
                // Keep this exact Binder even if the SDK later switches to another service.
                launch = {
                    check(binder.isBinderAlive && service.checkSelfPermission())
                    CapturedProcess.capture(McpRemoteProcess(service.newProcess(
                        arrayOf("/system/bin/sh"), null, workingDirectory.absolutePath)))
                }
            } else {
                val path = checkNotNull(suPath)
                expectedUid = 0
                launch = { CapturedProcess.capture(ProcessBuilder(path).directory(workingDirectory)
                    .redirectErrorStream(true).start()) }
            }
            process = launch()
            if (selected == ShellBackend.SU && !verifyRootUid(process)) {
                backendPolicy.rejectSu(policyEpoch)
                ShellSession.destroyProcess(process)
                return null
            }
            process.outputStream.apply { write("exec 2>&1\n".toByteArray(Charsets.US_ASCII)); flush() }
            val terminal = TerminalPrivilege(process, if (selected == ShellBackend.SU) "su" else "shizuku",
                expectedUid, { accessController.isEnabled() && authorizationEpoch == epoch },
                signal = { identity, name, timeout ->
                    TerminalSignalRunner.run(timeout,
                        "exec 2>&1\n" + terminalSignalScript(identity, name, apk), launch)
                }, released = { synchronized(authorizationLifecycleLock) { terminalProcesses -= it } })
            val notify = synchronized(authorizationLifecycleLock) {
                terminalProcesses += terminal
                if (!accessController.isEnabled() || epoch != authorizationEpoch) terminal.revoke() else null
            }
            // Ownership is returned even if authorization changed during native launch. The owner
            // receives a revoked, cleanup-only shell instead of losing a late-created process.
            process = null
            notify?.invoke()
            return terminal
        } catch (failure: Exception) {
            process?.let(ShellSession::destroyProcess)
            Logger.e("RootShell: 建立高权限终端失败 (Error=${failure.javaClass.simpleName})")
            return null
        }
    }

    /**
     * Opens stdout for one privileged command without buffering the complete result in memory.
     * Closing the stream also destroys and unregisters its backing process.
     *
     * The stream carries the command's standard output only. The managed shell merges stderr into
     * stdout for its text callers, which here would splice a diagnostic such as "Permission denied"
     * into the bytes of a file being downloaded; the reader detects failure by length instead.
     */
    internal fun openCommandInputStream(command: String): InputStream? {
        val managed = startManagedShell(workingDirectory = null) ?: return null
        return try {
            openCommandInput(managed.process, command, managed::close)
        } catch (exception: Exception) {
            managed.close()
            Logger.e("RootShell: 启动流式高权限命令失败 (Error=${exception.javaClass.simpleName})")
            null
        }
    }


    /** Closes the process and reader executor. A later call to [execute] can start them again. */
    fun shutdown() {
        val authority = mcpAuthority
        val detached = synchronized(authorizationLifecycleLock) {
            authorizationEpoch++
            authority.revokeDeferred() to detachLegacyResources()
        }
        detached.first.invoke()
        detached.second.close()
    }

    fun isAlive(): Boolean = accessController.isEnabled() && persistentShell.isAlive()

    fun getSessionType(): String? {
        if (!accessController.isEnabled()) return null
        return persistentShell.sessionType()
    }

    /**
     * Starts an authorized privileged shell.
     *
     * Selects one backend from authorization state. A failed Shizuku session never triggers su.
     */
    private fun startSession(): ShellSession? {
        if (!accessController.isEnabled()) return null
        val launched = startShellProcess(workingDirectory = null) ?: return null
        if (!accessController.isEnabled() || launched.authorizationEpoch != authorizationEpoch) {
            ShellSession.destroyProcess(launched.process)
            return null
        }
        return try {
            ShellSession.openRedirected(launched.process, launched.type)
        } catch (exception: Exception) {
            ShellSession.destroyProcess(launched.process)
            throw exception
        }
    }

    private fun startManagedShell(workingDirectory: File?): ManagedProcess? {
        if (!accessController.isEnabled()) return null
        val launched = startShellProcess(workingDirectory) ?: return null
        if (!accessController.isEnabled() || launched.authorizationEpoch != authorizationEpoch) {
            ShellSession.destroyProcess(launched.process)
            return null
        }

        var captured: ManagedProcess? = null
        return try {
            val managed = ManagedProcess(launched.process, launched.type).also { captured = it }
            // Shizuku does not expose ProcessBuilder.redirectErrorStream; configure the shell once.
            managed.process.outputStream.apply {
                write("exec 2>&1\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
            val registered = synchronized(authorizationLifecycleLock) {
                if (!accessController.isEnabled() || launched.authorizationEpoch != authorizationEpoch) false else {
                    synchronized(managedProcessLock) { managedProcesses += managed }
                    true
                }
            }
            if (!registered || !accessController.isEnabled() || launched.authorizationEpoch != authorizationEpoch) {
                managed.close()
                null
            } else {
                managed
            }
        } catch (exception: Exception) {
            captured?.close()
            Logger.e("RootShell: 初始化独立高权限 Shell 失败 (Error=${exception.javaClass.simpleName})")
            null
        }
    }

    private fun startShellProcess(workingDirectory: File?): LaunchedShell? {
        if (!accessController.isEnabled()) return null
        val launchEpoch = authorizationEpoch
        val policyEpoch = backendPolicy.epoch()
        val backend = backendPolicy.select(
                shizukuAuthorized = isShizukuAvailable(),
                shizukuRunning = runCatching { Shizuku.pingBinder() }.getOrDefault(false),
                suInstalled = System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
                    .filter { it.isNotBlank() }.any { File(it, "su").canExecute() },
                expectedEpoch = policyEpoch
            ) ?: return null
        if (!accessController.isEnabled() || authorizationEpoch != launchEpoch) return null
        // Backend selection is fixed before IO. No process launch or Binder call holds its lock.
        return when (backend) {
                ShellBackend.SHIZUKU -> startShizukuShell(workingDirectory)
                ShellBackend.SU -> startSuShell(workingDirectory).also {
                    if (it == null) backendPolicy.rejectSu(policyEpoch)
                }
            }?.copy(authorizationEpoch = launchEpoch)
    }

    private fun startSuShell(workingDirectory: File?): LaunchedShell? {
        var temporarySuProcess: Process? = null
        try {
            temporarySuProcess = ProcessBuilder("su")
                .redirectErrorStream(true)
                .apply {
                    if (workingDirectory != null) directory(workingDirectory)
                }
                .start()
            if (verifyRootUid(temporarySuProcess)) {
                val launched = LaunchedShell(temporarySuProcess, "su")
                temporarySuProcess = null
                Logger.i("RootShell: su Shell 已建立（Root 模式）。")
                return launched
            }
            Logger.i("RootShell: Root UID 校验未通过，本次启用期间不再请求 su。")
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            Logger.i("RootShell: su 启动被中断，取消本次高权限 Shell 建立。")
            return null
        } catch (exception: Exception) {
            Logger.i("RootShell: su 命令执行失败（${exception.javaClass.simpleName}）。")
        } finally {
            temporarySuProcess?.let(ShellSession::destroyProcess)
        }
        return null
    }

    private fun startShizukuShell(workingDirectory: File?): LaunchedShell? {
        var temporaryProcess: Process? = null
        try {
            @Suppress("DEPRECATION")
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            temporaryProcess = method.invoke(
                null,
                arrayOf("sh"),
                null,
                workingDirectory?.absolutePath
            ) as Process
            val remote = temporaryProcess as ShizukuRemoteProcess
            val launched = LaunchedShell(RemoteShellProcess(remote, remote::alive), "shizuku")
            val uid = Shizuku.getUid()
            Logger.i("RootShell: Shizuku Shell 已建立（${if (uid == 0) "Root" else "ADB"} 模式，UID=$uid，状态检查=alive）。")
            temporaryProcess = null
            return launched
        } catch (exception: Exception) {
            Logger.e("RootShell: 已授权的 Shizuku Shell 启动失败 (Error=${exception.javaClass.simpleName})")
            return null
        } finally {
            temporaryProcess?.let(ShellSession::destroyProcess)
        }
    }

    private fun closePrivilegedResources(expectedShell: PersistentShell) {
        val detached = synchronized(authorizationLifecycleLock) {
            if (persistentShell === expectedShell) detachLegacyResources() else null
        }
        detached?.close()
    }

    /** Caller holds only the lifecycle lock. Snapshot construction does no IO or callbacks. */
    private fun detachLegacyResources(): LegacyResources {
        val shell = persistentShell
        shell.retire()
        persistentShell = newPersistentShell()
        val processes = synchronized(managedProcessLock) {
            managedProcesses.toList().also { managedProcesses.clear() }
        }
        val terminals = terminalProcesses.map { it.revoke() }
        return LegacyResources(shell, processes, terminals)
    }

    private class LegacyResources(val shell: PersistentShell, val processes: List<ManagedProcess>,
        val terminals: List<() -> Unit>) {
        fun close() {
            terminals.forEach { runCatching(it) }
            try { shell.shutdown() }
            finally { processes.forEach { runCatching { it.forceClose() } } }
        }
    }

    private fun unregister(managedProcess: ManagedProcess) {
        synchronized(managedProcessLock) {
            managedProcesses -= managedProcess
        }
    }

    private fun verifyRootUid(process: Process): Boolean {
        val reader = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "nezha-root-auth").apply { isDaemon = true }
        }
        try {
            val session = ShellSession.openRedirected(process, "su")
            val marker = ShellMarker(newMarkerToken())
            session.writeCommand("id -u", marker)
            val result = reader.submit<ShellReadResult> {
                ShellProtocolReader(maxOutputBytes = 1024).read(session.input, marker)
            }.get(DEFAULT_SHELL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            return result.exitCode == 0 && !result.truncated && result.output.trim() == "0"
        } finally {
            reader.shutdownNow()
        }
    }

    private fun isShizukuAvailable(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (exception: Exception) {
            Logger.e("RootShell: 检测 Shizuku 状态时异常 (Error=${exception.javaClass.simpleName})")
            false
        }
    }

    private fun newMarkerToken(): String {
        val randomBytes = ByteArray(MARKER_RANDOM_BYTES)
        markerRandom.nextBytes(randomBytes)
        val hex = CharArray(randomBytes.size * 2)
        val alphabet = "0123456789abcdef"
        for (index in randomBytes.indices) {
            val value = randomBytes[index].toInt() and 0xff
            hex[index * 2] = alphabet[value ushr 4]
            hex[index * 2 + 1] = alphabet[value and 0x0f]
        }
        return String(hex)
    }

    private data class LaunchedShell(
        val process: Process,
        val type: String,
        val authorizationEpoch: Long = 0
    )

    internal class ManagedProcess internal constructor(
        rawProcess: Process,
        val type: String
    ) : AutoCloseable {
        val process: CapturedProcess = CapturedProcess.capture(rawProcess)
        private val closed = AtomicBoolean()

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            unregister(this)
            destroyCapturedProcess()
        }

        internal fun forceClose() {
            if (!closed.compareAndSet(false, true)) return
            destroyCapturedProcess()
        }

        private fun destroyCapturedProcess() {
            runCatching { process.destroy() }
            runCatching { process.closeStreams() }
        }
    }

}

internal enum class ShellBackend {
    SHIZUKU,
    SU
}

/** Remembers the selected backend until the user disables privileged mode. No launch fallback. */
internal class ShellBackendPolicy {
    private var selected: ShellBackend? = null
    private var suRejected = false
    private var generation = 0L

    @Synchronized
    fun epoch(): Long = generation

    @Synchronized
    fun select(
        shizukuAuthorized: Boolean, shizukuRunning: Boolean, suInstalled: Boolean,
        expectedEpoch: Long? = null
    ): ShellBackend? {
        if (expectedEpoch != null && expectedEpoch != generation) return null
        if (selected == ShellBackend.SHIZUKU) return if (shizukuAuthorized) selected else null
        if (selected == ShellBackend.SU) return if (suRejected || !suInstalled) null else selected
        selected = when {
            shizukuAuthorized || shizukuRunning -> ShellBackend.SHIZUKU
            !suInstalled || suRejected -> null
            else -> ShellBackend.SU
        }
        return if (selected == ShellBackend.SHIZUKU && !shizukuAuthorized) null else selected
    }

    @Synchronized
    fun rejectSu(expectedEpoch: Long? = null) {
        if (expectedEpoch == null || expectedEpoch == generation) suRejected = true
    }

    @Synchronized
    fun suAllowed(expectedEpoch: Long): Boolean = generation == expectedEpoch && selected == ShellBackend.SU && !suRejected

    @Synchronized
    fun reset() {
        generation++
        selected = null
        suRejected = false
    }
}

/** Command text and exception messages can both contain credentials; retain only the failure type. */
internal fun logShellCommandFailure(failure: Throwable) {
    Logger.e("RootShell: 命令或会话失败，正在重置会话 (Error=${failure.javaClass.simpleName})")
}
