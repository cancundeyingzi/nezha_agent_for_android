package com.nezhahq.agent.executor

import android.os.Build
import androidx.annotation.RequiresApi
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.task.RemoteCapabilityPolicy
import com.nezhahq.agent.core.task.TaskTypes
import com.nezhahq.agent.util.Logger
import com.nezhahq.agent.util.TcpConnector
import com.nezhahq.agent.util.awaitResultWithin
import com.nezhahq.agent.util.readLimitedUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import proto.Nezha.Task
import proto.Nezha.TaskResult
import java.io.Closeable
import java.io.InterruptedIOException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal sealed interface ProcessWaitResult {
    data class Exited(val exitCode: Int) : ProcessWaitResult

    data object TimedOut : ProcessWaitResult
}

/**
 * Process operations that are safe on every supported Android API level.
 *
 * The SDK value and blocking primitives are injected so JVM tests do not need an Android runtime.
 * Waiting deliberately uses only [Process.exitValue], because Android did not expose the timed
 * `Process.waitFor` overload until API 26.
 */
internal class ProcessCompatibility(
    private val sdkInt: Int,
    private val destroyForcibly: (Process) -> Unit,
    private val pollIntervalMillis: Long = 10L,
    private val nanoTime: () -> Long = System::nanoTime,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val destroy: (Process) -> Unit = { it.destroy() }
) {
    init {
        require(pollIntervalMillis > 0) { "pollIntervalMillis must be positive" }
    }

    @Throws(InterruptedException::class)
    fun waitFor(process: Process, timeoutMillis: Long): ProcessWaitResult {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        val deadlineNanos = nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        return waitForUntil(deadlineNanos, process::exitValue)
    }

    @Throws(InterruptedException::class)
    fun waitForUntil(deadlineNanos: Long, exitValue: () -> Int): ProcessWaitResult {
        while (true) {
            if (hasReachedDeadline(nanoTime(), deadlineNanos)) {
                return ProcessWaitResult.TimedOut
            }

            val exitCode = try {
                exitValue()
            } catch (_: IllegalThreadStateException) {
                null
            }
            if (exitCode != null) {
                return if (hasReachedDeadline(nanoTime(), deadlineNanos)) {
                    ProcessWaitResult.TimedOut
                } else {
                    ProcessWaitResult.Exited(exitCode)
                }
            }

            val remainingNanos = deadlineNanos - nanoTime()
            if (remainingNanos <= 0) return ProcessWaitResult.TimedOut
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
            try {
                sleep(minOf(pollIntervalMillis, remainingMillis))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            }
        }
    }

    fun terminate(process: Process) {
        try {
            if (sdkInt >= FORCE_DESTROY_MIN_SDK) {
                destroyForcibly(process)
            } else {
                destroy(process)
            }
        } catch (_: Exception) {
            // Stream cleanup below must still run if a vendor Process implementation rejects destroy.
        } finally {
            closeStreams(process)
        }
    }

    fun closeStreams(process: Process) {
        closeQuietly { process.outputStream } // child stdin
        closeQuietly { process.inputStream } // child stdout
        closeQuietly { process.errorStream } // child stderr
    }

    private inline fun closeQuietly(stream: () -> Closeable) {
        try {
            stream().close()
        } catch (_: Exception) {
            // Each stream is attempted independently.
        }
    }

    private companion object {
        const val FORCE_DESTROY_MIN_SDK = 26
    }
}

/** Keeps the API 26 symbol out of classes loaded on Android 6 and 7. */
@RequiresApi(Build.VERSION_CODES.O)
private object Api26ProcessDestroyer : (Process) -> Unit {
    override fun invoke(process: Process) {
        process.destroyForcibly()
    }
}

internal sealed interface ProcessExecutionResult {
    val output: String

    data class Exited(val exitCode: Int, override val output: String) : ProcessExecutionResult

    data class TimedOut(override val output: String) : ProcessExecutionResult
}

private sealed interface ProcessExecutionState {
    data object Running : ProcessExecutionState
    data class Exited(val exitCode: Int) : ProcessExecutionState
    data object TimedOut : ProcessExecutionState
    data object Cancelled : ProcessExecutionState
    data object Failed : ProcessExecutionState
}

/** Coordinates output draining, the absolute deadline, cancellation, and process cleanup. */
internal class ProcessExecutionOrchestrator(
    private val processCompatibility: ProcessCompatibility,
    private val nanoTime: () -> Long = System::nanoTime,
    private val delayMillis: suspend (Long) -> Unit = { delay(it) }
) {
    suspend fun executeUntil(
        process: CommandProcess,
        deadlineNanos: Long,
        maxOutputBytes: Int
    ): ProcessExecutionResult = coroutineScope {
        val state = AtomicReference<ProcessExecutionState>(ProcessExecutionState.Running)

        fun claimAndTerminate(terminalState: ProcessExecutionState) {
            if (state.compareAndSet(ProcessExecutionState.Running, terminalState)) {
                process.terminate()
            }
        }

        val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
            while (state.get() === ProcessExecutionState.Running) {
                val remainingNanos = deadlineNanos - nanoTime()
                if (remainingNanos <= 0) {
                    claimAndTerminate(ProcessExecutionState.TimedOut)
                    return@launch
                }
                delayMillis(TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L))
            }
        }

        var output = ""
        try {
            val waitResult = runCancellableBlocking(
                onCancellation = { claimAndTerminate(ProcessExecutionState.Cancelled) }
            ) { isActive ->
                output = readLimitedUtf8(process.openOutput(), maxOutputBytes)
                processCompatibility.waitForUntil(deadlineNanos) {
                    if (!isActive()) throw CancellationException("Process execution cancelled")
                    process.exitValue()
                }
            }

            when (waitResult) {
                is ProcessWaitResult.Exited -> state.compareAndSet(
                    ProcessExecutionState.Running,
                    ProcessExecutionState.Exited(waitResult.exitCode)
                )

                ProcessWaitResult.TimedOut -> claimAndTerminate(ProcessExecutionState.TimedOut)
            }
            watchdog.cancelAndJoin()

            when (val terminalState = state.get()) {
                is ProcessExecutionState.Exited -> ProcessExecutionResult.Exited(
                    exitCode = terminalState.exitCode,
                    output = output
                )

                ProcessExecutionState.TimedOut -> ProcessExecutionResult.TimedOut(output)
                ProcessExecutionState.Cancelled -> throw CancellationException("Process execution cancelled")
                ProcessExecutionState.Failed -> error("Process execution failed without an exception")
                ProcessExecutionState.Running -> error("Process execution did not reach a terminal state")
            }
        } catch (cancelled: CancellationException) {
            claimAndTerminate(ProcessExecutionState.Cancelled)
            throw cancelled
        } catch (failure: Throwable) {
            if (failure is Exception && state.get() === ProcessExecutionState.TimedOut) {
                return@coroutineScope ProcessExecutionResult.TimedOut(output)
            }
            claimAndTerminate(ProcessExecutionState.Failed)
            throw failure
        } finally {
            watchdog.cancel()
            if (state.get() is ProcessExecutionState.Exited) {
                process.close()
            }
        }
    }
}

private suspend fun <T> runCancellableBlocking(
    onCancellation: () -> Unit,
    block: (isActive: () -> Boolean) -> T
): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { onCancellation() }
    if (!continuation.isActive) return@suspendCancellableCoroutine

    try {
        val result = block { continuation.isActive }
        if (continuation.isActive) continuation.resume(result)
    } catch (failure: Throwable) {
        if (continuation.isActive) continuation.resumeWithException(failure)
    }
}

private fun hasReachedDeadline(nowNanos: Long, deadlineNanos: Long): Boolean =
    nowNanos - deadlineNanos >= 0

/**
 * 任务执行器：处理面板下发的各类监控任务。
 *
 * ## 支持的任务类型
 * - **TaskType 1 (HTTPGet)**：HTTP/HTTPS 健康检查，支持 SSL 证书到期解析
 * - **TaskType 2 (ICMPPing)**：ICMP Ping 探测
 * - **TaskType 3 (TCPPing)**：TCP 端口连通性探测
 * - **TaskType 4 (Command)**：远程命令执行（带 2 小时超时保护）
 * - **TaskType 7 (Keepalive)**：确认探针存活
 *
 * ## 安全说明
 * - HTTPGet 严格校验证书链和主机名，校验失败直接报告失败
 * - Command 与交互终端共用远程 Shell 授权，默认禁用
 * - Command 执行设有 2 小时硬超时，防止死循环脚本阻塞协程
 * - 异常只记 TaskID 与异常类名：命令与 URL 常带凭据，日志窗和 logcat 都可读
 */
object TaskExecutor {

    /** 命令执行超时时间：2 小时（毫秒），对齐官方 Go Agent 的 time.Hour * 2 */
    private const val COMMAND_TIMEOUT_MS = 2L * 60 * 60 * 1000
    private const val MAX_COMMAND_OUTPUT_BYTES = 1024 * 1024
    private const val MAX_PING_OUTPUT_BYTES = 16 * 1024
    private const val MAX_LOGGED_UNSUPPORTED_TYPES = 64
    private val loggedUnsupportedTypes = LinkedHashSet<Long>()
    private val processCompatibility by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ProcessCompatibility(
                sdkInt = Build.VERSION.SDK_INT,
                destroyForcibly = Api26ProcessDestroyer
            )
        } else {
            ProcessCompatibility(
                sdkInt = Build.VERSION.SDK_INT,
                // The compatibility layer never selects this strategy below API 26.
                destroyForcibly = { process -> process.destroy() }
            )
        }
    }
    private val processOrchestrator by lazy {
        ProcessExecutionOrchestrator(processCompatibility)
    }

    // Defaults retain platform certificate trust and hostname verification. There is no insecure retry.
    private val monitoringClient by lazy { createMonitoringClient() }

    // ──────────────────────────────────────────────────────────────────────────
    // 任务执行入口
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * 执行面板下发的任务并返回结果。
     *
     * @param task              面板下发的任务描述（含类型、ID、数据）
     * @param capabilities locally granted remote task capabilities
     * @return TaskResult       包含延时、成功状态和数据的执行结果
     */
    internal suspend fun executeTask(
        task: Task,
        capabilities: RemoteCapabilities,
        apk: String,
        tcpConnector: TcpConnector = TcpConnector.shared,
        commandTimeoutMillis: Long = COMMAND_TIMEOUT_MS
    ): TaskResult = withContext(Dispatchers.IO) {
        val resultBuilder = TaskResult.newBuilder()
            .setId(task.id)
            .setType(task.type)

        RemoteCapabilityPolicy.denialReason(task.type, capabilities)?.let { reason ->
            return@withContext resultBuilder
                .setSuccessful(false)
                .setData(reason)
                .build()
        }

        try {
            when (task.type) {
                // ── TaskType 1：HTTPGet 健康检查 + SSL 证书解析 ──────────────
                TaskTypes.HTTP_GET -> {
                    val url = parseHost(task.data).toHttpUrlOrNull()
                        ?: return@withContext resultBuilder.setSuccessful(false)
                            .setData("Invalid HTTP or HTTPS URL").build()
                    val start = System.nanoTime()
                    val request = Request.Builder().url(url).build()
                    // 总时限覆盖整个探测，协程取消时停止请求，由回调关闭 Response。
                    // A late callback must not mutate the builder handling a deadline.
                    return@withContext monitoringClient.newCall(request)
                        .awaitResultWithin(MONITORING_CALL_TIMEOUT_MS) { response ->
                            val successful = response.code in 200..399
                            val data = if (successful) {
                                (response.handshake?.peerCertificates?.firstOrNull() as? X509Certificate)
                                    ?.let(::tlsCertificateReport).orEmpty()
                            } else {
                                // The reason phrase can include a reflected URL.
                                "HTTP ${response.code}"
                            }
                            TaskResult.newBuilder().setId(task.id).setType(task.type)
                                .setDelay(elapsedMillis(start)).setSuccessful(successful).setData(data).build()
                        }
                }

                // ── TaskType 2：ICMP Ping ────────────────────────────────────
                TaskTypes.ICMP_PING -> {
                    val host = parseHost(task.data)
                    val start = System.nanoTime()
                    // API 23 x86_64 ART can emit faulty code for the six-argument
                    // filled-new-array/range emitted for ProcessBuilder's vararg overload.
                    val command = ArrayList<String>(6).apply {
                        add("ping")
                        add("-c")
                        add("1")
                        add("-w")
                        add("5")
                        add(host)
                    }
                    val process = ProcessBuilder(command).start()
                    var exitedNormally = false
                    try {
                        // exitValue 轮询兼容 API 23；不调用 API 26 才提供的带超时 waitFor。
                        val waitResult = processCompatibility.waitFor(process, timeoutMillis = 10_000)
                        exitedNormally = waitResult is ProcessWaitResult.Exited
                        val elapsed = elapsedMillis(start)
                        val replied = waitResult is ProcessWaitResult.Exited && waitResult.exitCode == 0
                        // 进程已退出，输出只有几百字节，此时读取不会阻塞。
                        val roundTrip = if (replied) {
                            parsePingRoundTripMillis(readLimitedUtf8(process.inputStream, MAX_PING_OUTPUT_BYTES))
                        } else {
                            null
                        }
                        resultBuilder.setDelay(roundTrip ?: elapsed).setSuccessful(replied)
                    } finally {
                        if (exitedNormally) {
                            processCompatibility.closeStreams(process)
                        } else {
                            processCompatibility.terminate(process)
                        }
                    }
                }

                // ── TaskType 3：TCP Ping ─────────────────────────────────────
                TaskTypes.TCP_PING -> {
                    val params = when (val parsed = parseTcpTarget(task.data)) {
                        is HostPort.Result.Parsed -> parsed
                        is HostPort.Result.Invalid -> throw IllegalArgumentException(parsed.reason)
                    }
                    val start = System.nanoTime()
                    try {
                        tcpConnector.connect(params.host, params.port, 5_000).use {
                            val delay = elapsedMillis(start)
                            resultBuilder.setDelay(delay).setSuccessful(true)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        logTaskFailure(task.id, e)
                        resultBuilder.setDelay(0f).setSuccessful(false).setData(e.message ?: "TCP probe failed")
                    }
                }

                // ── TaskType 4：远程命令执行（带超时保护）─────────────────────
                TaskTypes.COMMAND -> {
                    reportCommandResult(resultBuilder) { runCommand(apk, task.data, commandTimeoutMillis) }
                }

                TaskTypes.KEEPALIVE -> {
                    Logger.i("TaskRouter: 收到 Keepalive 任务 (TaskID=${task.id})")
                    resultBuilder.setSuccessful(true).setData("")
                }

                else -> {
                    val type = task.type
                    val message = if (TaskTypes.isKnownUnsupportedOnAndroid(type)) {
                        TaskTypes.unsupportedMessage(task.type)
                    } else {
                        "Unknown task type ${task.type} on Android Agent."
                    }
                    if (shouldLogUnsupportedType(type)) {
                        Logger.i("TaskRouter: $message (TaskID=${task.id})")
                    }
                    resultBuilder.setSuccessful(false).setData(message)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logTaskFailure(task.id, e)
            val message = if (task.type == TaskTypes.HTTP_GET) {
                when (e) {
                    is SSLException -> "HTTPS handshake or certificate verification failed"
                    is InterruptedIOException -> "HTTP request timed out"
                    else -> "HTTP request failed"
                }
            } else e.message ?: "Unknown error"
            resultBuilder.setSuccessful(false).setData(message)
        }

        return@withContext resultBuilder.build()
    }

    private fun elapsedMillis(startNanos: Long): Float = (System.nanoTime() - startNanos) / 1_000_000f

    private fun shouldLogUnsupportedType(type: Long): Boolean {
        synchronized(loggedUnsupportedTypes) {
            if (type in loggedUnsupportedTypes) return false
            if (loggedUnsupportedTypes.size >= MAX_LOGGED_UNSUPPORTED_TYPES) {
                val iterator = loggedUnsupportedTypes.iterator()
                if (iterator.hasNext()) {
                    iterator.next()
                    iterator.remove()
                }
            }
            loggedUnsupportedTypes.add(type)
            return true
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 命令执行（带超时 + 进程销毁）
    // ──────────────────────────────────────────────────────────────────────────

    private suspend fun runCommand(apk: String, command: String, timeoutMillis: Long): ProcessExecutionResult {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        return processOrchestrator.executeUntil(startLegacyCommand(apk, command), deadline, MAX_COMMAND_OUTPUT_BYTES)
    }

    internal suspend fun reportCommandResult(
        builder: TaskResult.Builder,
        nanoTime: () -> Long = System::nanoTime,
        run: suspend () -> ProcessExecutionResult
    ) {
        val started = nanoTime()
        val execution = try {
            run()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logTaskFailure(builder.id, e)
            builder.setData(e.message ?: "Unknown error").setSuccessful(false)
            return
        } finally {
            builder.delay = ((nanoTime() - started) / 1_000_000_000.0).toFloat()
        }
        when (execution) {
            is ProcessExecutionResult.Exited -> builder.setData(execution.output).setSuccessful(execution.exitCode == 0)
            is ProcessExecutionResult.TimedOut -> {
                val seconds = builder.delay.toLong()
                Logger.i("TaskExecutor: 命令执行超时（${seconds}s），已终止 (TaskID=${builder.id})")
                builder.setData("Command execution timed out after ${seconds}s.\n${execution.output}").setSuccessful(false)
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 参数解析
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * TCP Ping 省略端口时使用的端口。
     *
     * 取 80 是为了与下面 JSON 分支历史上的 `optInt("port", 80)` 保持一致：同一个目标
     * 写成 `{"host":"x"}` 还是写成 `x`，不应该连到不同端口。80 也是这类探测最常见的目标。
     */
    private const val DEFAULT_TCP_PING_PORT = 80

    /**
     * 解析 HTTPGet / ICMPPing 的目标主机。
     *
     * 支持两种格式：
     * 1. JSON 格式：`{"host": "example.com"}`
     * 2. 纯字符串格式：`"example.com"`（兼容旧版面板）
     *
     * 这里刻意**不**拆 `host:port`：HTTPGet 拿到的是完整 URL，`https://example.com` 里的
     * 冒号不是端口分隔符，拆了会把 host 变成 `https`。需要端口的 TCP Ping 走 [parseTcpTarget]。
     */
    private fun parseHost(data: String): String = try {
        JSONObject(data).optString("host", data)
    } catch (_: Exception) {
        data
    }

    /**
     * 解析 TCP Ping 的目标。
     *
     * 支持两种格式：
     * 1. JSON 格式：`{"host": "example.com", "port": 80}`
     * 2. 纯字符串格式：`example.com:80` / `[::1]:8080` / `example.com`（兼容旧版面板）
     *
     * 纯字符串分支此前是 `TaskParams(host = data)`：host 变成整串 `example.com:80`、port 留 0，
     * 连接必然失败——文档声称支持的格式其实一次都没通过。现在与 NAT 共用 [HostPort] 的规则。
     */
    private fun parseTcpTarget(data: String): HostPort.Result {
        val input = data.trim()
        if (!input.startsWith("{")) {
            return HostPort.parse(input, defaultPort = DEFAULT_TCP_PING_PORT)
        }
        val json = try {
            JSONObject(input)
        } catch (_: Exception) {
            return HostPort.Result.Invalid("无效的 TCP 目标 JSON")
        }
        val host = json.optString("host", "").trim()
        val port = if (json.has("port")) {
            json.optString("port").toIntOrNull()
                ?: return HostPort.Result.Invalid("无效的端口号")
        } else {
            DEFAULT_TCP_PING_PORT
        }
        return HostPort.of(host, port)
    }
}

/** Uses the platform trust store and OkHttp's default hostname verifier. */
internal const val MONITORING_CALL_TIMEOUT_MS = 15_000L

internal fun createMonitoringClient(callTimeoutMillis: Long = MONITORING_CALL_TIMEOUT_MS): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.SECONDS)
    .callTimeout(callTimeoutMillis, TimeUnit.MILLISECONDS)
    .build()

/** Do not pass the exception to Logger: its message and causes can include commands or secrets. */
internal fun logTaskFailure(taskId: Long, failure: Throwable) {
    Logger.e("TaskExecutor: 任务失败 (TaskID=$taskId, Error=${failure.javaClass.simpleName})")
}
