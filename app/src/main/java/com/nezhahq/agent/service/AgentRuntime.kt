package com.nezhahq.agent.service

import android.content.Context
import android.os.SystemClock
import com.nezhahq.agent.collector.GeoIpCollector
import com.nezhahq.agent.collector.GpuCollector
import com.nezhahq.agent.collector.GpuUsageSampler
import com.nezhahq.agent.collector.SystemInfoCollector
import com.nezhahq.agent.collector.SystemStateCollector
import com.nezhahq.agent.core.mcp.McpPolicy
import com.nezhahq.agent.core.mcp.McpTaskFamily
import com.nezhahq.agent.core.model.AgentConfig
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability
import com.nezhahq.agent.executor.FileManager
import com.nezhahq.agent.executor.NatManager
import com.nezhahq.agent.executor.TerminalManager
import com.nezhahq.agent.executor.TerminalSessionOwner
import com.nezhahq.agent.executor.TaskExecutor
import com.nezhahq.agent.grpc.GrpcConnection
import com.nezhahq.agent.grpc.GrpcConnectionState
import com.nezhahq.agent.grpc.openTaskStream
import com.nezhahq.agent.mcp.McpSession
import com.nezhahq.agent.mcp.McpTaskBackend
import com.nezhahq.agent.mcp.transfer.TransferSession
import com.nezhahq.agent.mcp.transfer.ScopedTransferDownload
import com.nezhahq.agent.mcp.workspace.R2WorkspaceAccess
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import com.nezhahq.agent.mcp.workspace.WorkspaceMutationBackend
import com.nezhahq.agent.grpc.GrpcTransportMode
import com.nezhahq.agent.util.privateMcpWorkspace
import com.nezhahq.agent.mcp.exec.McpExecBackend
import com.nezhahq.agent.mcp.fs.McpFsBackend
import com.nezhahq.agent.mcp.privileged.McpHelperLaunchers
import com.nezhahq.agent.mcp.privileged.PrivilegedWorkspaceDownload
import com.nezhahq.agent.mcp.privileged.PrivilegedWorkspaceMutations
import com.nezhahq.agent.mcp.transport.HelperLifecycleOwner
import com.nezhahq.agent.mcp.transport.McpHelperTransport
import com.nezhahq.agent.service.keepalive.KeepAliveController
import com.nezhahq.agent.util.Logger
import com.nezhahq.agent.util.DashboardSessionWatchdog
import com.nezhahq.agent.util.RootShell
import com.nezhahq.agent.util.TcpConnector
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import proto.Nezha.GeoIP

internal fun interface RuntimeKeepAliveFactory {
    fun create(context: Context, scope: CoroutineScope): KeepAliveController
}

/** One configuration snapshot's composition root and complete, retryable lifecycle owner. */
internal class AgentRuntime(
    context: Context,
    private val config: AgentConfig,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    statusSink: (GrpcConnectionState, String) -> Unit,
    // The composition point must wire observable state; a silent default would hide an idle runtime.
    private val grpcConnection: GrpcConnection,
    private val networkRegistrar: RuntimeNetworkRegistrar =
        AndroidRuntimeNetworkRegistrar(context.applicationContext),
    keepAliveFactory: RuntimeKeepAliveFactory = RuntimeKeepAliveFactory(KeepAliveController::create),
    fetchGeoIp: suspend () -> GeoIP? = GeoIpCollector::fetchGeoIP,
    private val prepareUploads: suspend (File) -> Unit = ::cleanupStaleUploads,
    tcpConnector: TcpConnector = TcpConnector.shared,
    private val liveCapabilities: LiveRemoteCapabilities? = null,
    private val gpuCollector: GpuCollector = GpuCollector()
) : AgentRuntimeHandle {
    private val appContext = context.applicationContext
    private val lifecycleLock = Any()
    private val supervisor = SupervisorJob()
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Logger.e("AgentRuntime: 协程未捕获异常（已兜底，不闪退）", throwable)
    }
    private val scope = CoroutineScope(ioDispatcher + supervisor + exceptionHandler)
    private val keepAliveController = keepAliveFactory.create(appContext, scope)
    private val helperLifecycle = HelperLifecycleOwner()
    private val terminalSessions = TerminalSessionOwner()
    private val gpuUsageSampler = GpuUsageSampler(
        gpuCollector::getGpuUsages, SystemClock::elapsedRealtime, DashboardSessionWatchdog.STATE_REPORT_INTERVAL_MS
    )
    private val stateCollector = SystemStateCollector(appContext, gpuCollector, ioDispatcher, gpuUsageSampler::recent)
    private val metricReporter = MetricReporter(
        runtimeScope = scope,
        collectHost = {
            SystemInfoCollector.getHostInfo(
                context = appContext,
                appVersion = runtimeAppVersionName(appContext),
                gpuCollector = gpuCollector,
                isRootMode = RootShell.isAuthorized()
            )
        },
        collectState = { stateCollector.getState(RootShell.isAuthorized()) },
        fetchGeoIp = fetchGeoIp,
        invalidateGeoIp = GeoIpCollector::invalidateNetwork,
        awaitGpuName = gpuCollector.hardwareInfo::awaitName,
        currentGeoIpReporter = {
            val stub = grpcConnection.stub
            if (stub == null) null else { geoIp -> stub.reportGeoIP(geoIp); Unit }
        }
    )
    // The false branch stays lazy: constructing an ordinary runtime never discovers su/Shizuku.
    private val mcpLauncher = McpHelperLaunchers.select(appContext, config.rootMode, helperLifecycle)
    private val privilegedRead: ScopedTransferDownload? = if (config.rootMode)
        PrivilegedWorkspaceDownload(mcpLauncher, helperLifecycle)::transfer else null
    private val mcpExec = McpExecBackend(mcpLauncher, McpHelperTransport(helperLifecycle))
    private val mcpFs = McpFsBackend(mcpLauncher, McpHelperTransport(helperLifecycle))
    private val privilegedMutations = if (config.rootMode) PrivilegedWorkspaceMutations(mcpLauncher, helperLifecycle) else null
    private val mutations = WorkspaceMutationBackend(::bindWorkspace, privilegedMutations)
    private val mcpBackend = McpTaskBackend { task, snapshot, reserveResult ->
        when (McpPolicy.family(task.type)) {
            McpTaskFamily.EXEC -> mcpExec.execute(task, snapshot, reserveResult = reserveResult)
            else -> mcpFs.execute(task, snapshot, reserveResult = reserveResult)
        }
    }
    private val taskDispatcher: TaskDispatcher = TaskDispatcher(config.remoteCapabilities, { streamScope, capabilities ->
        McpSession(streamScope, capabilities, mcpBackend, mutations = mutations)
    }, executeShortTask = { task, capabilities ->
        TaskExecutor.executeTask(task, capabilities, appContext.applicationInfo.sourceDir, tcpConnector)
    }, liveCapabilities = liveCapabilities, reportConfig = { task, grants ->
        val activeConfig = config.takeIf {
            supervisor.isActive && liveCapabilities?.storageStatus()?.isUsable != false &&
                synchronized(lifecycleLock) { state == LifecycleState.RUNNING }
        }
        RemoteConfigQuery.report(task, activeConfig, grants, grpcConnection.transportMode == GrpcTransportMode.TLS)
    })

    private fun bindWorkspace(required: RemoteCapability, grants: RemoteCapabilities): R2WorkspaceAccess {
        val directory = grants.mcpWorkDirectory
        val epoch = liveCapabilities?.workspaceEpoch(required)
        fun validate(now: RemoteCapabilities) {
            if (directory.isEmpty() || directory != now.mcpWorkDirectory || !now.isEnabled(required) ||
                epoch != liveCapabilities?.workspaceEpoch(required) || !supervisor.isActive)
                throw WorkspaceFailure("permission_denied")
        }
        val check = { validate(taskDispatcher.capabilities()) }
        check()
        val authorize: (() -> Unit) -> Unit = { action ->
            if (liveCapabilities != null) liveCapabilities.claim(taskDispatcher.capabilities(), ::validate, action)
            else { check(); action() }
        }
        val files = WorkspaceFiles(File(directory), privateMcpWorkspace(appContext), authorize)
        return R2WorkspaceAccess(files, check, authorize)
    }
    private val connectionSupervisor = ConnectionSupervisor(
        connection = grpcConnection,
        statusSink = statusSink,
        reportInitial = { stub ->
            metricReporter.reportInitial(
                sessionScope = this,
                reportHost = { stub.reportSystemInfo2(it) }
            )
        },
        reportState = { stub, onReceipt -> metricReporter.reportState({ stub.reportSystemState(it) }, onReceipt) },
        dispatchTasks = { stub ->
            taskDispatcher.run(stub::openTaskStream, createTransfers = { registration ->
                TransferSession(registration, { stub.withMaxInboundMessageSize(1024 * 1024 + 8).iOStream(it) },
                    bind = { upload -> bindWorkspace(if (upload) RemoteCapability.MCP_WRITE else RemoteCapability.FILE_MANAGER,
                        taskDispatcher.capabilities()) },
                    privilegedDownload = privilegedRead, privilegedMutations = privilegedMutations)
            }) { sessionScope, results ->
                StreamSessionManager(sessionScope, results, runSession = { request ->
                    when (request) {
                        is StreamTaskRequest.Terminal -> TerminalManager(appContext, stub, request.streamId, terminalSessions).run()
                        is StreamTaskRequest.Nat -> NatManager(stub, request.streamId, request.host, tcpConnector).run()
                        is StreamTaskRequest.FileManager -> FileManager(appContext, stub, request.streamId).run()
                    }
                })
            }
        }
    )

    private var state = LifecycleState.NEW

    private var networkRegistration: RuntimeNetworkRegistration? = null
    private val shutdownCoordinator = RuntimeShutdownCoordinator(
        cancelAndJoinWork = {
            helperLifecycle.beginShutdown()
            terminalSessions.beginShutdown()
            supervisor.cancel()
            val failures = mutableListOf<Throwable>()
            try { terminalSessions.close() } catch (failure: Throwable) { failures += failure }
            try { helperLifecycle.close() } catch (failure: Throwable) { failures += failure }
            failures.firstOrNull()?.let { first ->
                failures.drop(1).filter { it !== first }.forEach(first::addSuppressed)
                throw first
            }
            supervisor.join()
        },
        closeNetwork = {
            networkRegistration?.close()
            networkRegistration = null
        },
        closeKeepAlive = {
            keepAliveController.closeWithin(KEEP_ALIVE_CLOSE_TIMEOUT_MILLIS)
        },
        closeGrpc = grpcConnection::close,
        onKeepAliveCloseIncomplete = {
            Logger.e("AgentRuntime: 保活资源清理超时，继续其余运行时清理")
        }
    )

    override suspend fun start() {
        synchronized(lifecycleLock) {
            when (state) {
                LifecycleState.RUNNING, LifecycleState.STARTING -> return
                LifecycleState.STOPPING, LifecycleState.STOPPED ->
                    error("A stopped AgentRuntime cannot be reused.")
                LifecycleState.NEW -> state = LifecycleState.STARTING
            }
        }

        // Privileged authorization is applied by AgentRuntimeController before this runs, so that
        // acquiring and releasing it stay in one place rather than split across two classes.
        // The previous runtime is fully stopped by that controller. Finish removing its upload
        // residue before a new connection can deliver tasks that create identically named caches.
        withContext(ioDispatcher) {
            prepareUploads(appContext.cacheDir)
            val directory = privateMcpWorkspace(appContext)
            if (File(directory.parentFile, ".nezha-mcp-stage-registry").exists()) {
                try { WorkspaceFiles(directory, directory).recoverStaging() }
                catch (failure: WorkspaceFailure) { Logger.e("MCP 暂存记录仍待清理") }
            }
            currentCoroutineContext().ensureActive()
        }
        grpcConnection.connect()
        withContext(mainDispatcher) {
            keepAliveController.reconfigure(config.keepAlive)
        }
        networkRegistration = networkRegistrar.register(metricReporter::onNetworkAvailable)
        scope.launch { gpuUsageSampler.run(RootShell::isAuthorized) }
        scope.launch { connectionSupervisor.run() }
        synchronized(lifecycleLock) { state = LifecycleState.RUNNING }
    }

    override suspend fun updateCapabilities(capabilities: RemoteCapabilities) {
        taskDispatcher.updateCapabilities(capabilities)
    }

    /**
     * Stops this runtime, and may be called again after a failed attempt.
     *
     * [RuntimeShutdownCoordinator] skips the phases that already succeeded, so a retry resumes at
     * the failed one. Only a fully successful teardown is terminal; a caller arriving while another
     * teardown is in flight waits for it instead of returning while resources are still held.
     */
    override suspend fun stop() {
        val alreadyStopped = synchronized(lifecycleLock) {
            if (state == LifecycleState.STOPPED) {
                true
            } else {
                state = LifecycleState.STOPPING
                false
            }
        }
        if (alreadyStopped) return

        shutdownCoordinator.close()
        synchronized(lifecycleLock) { state = LifecycleState.STOPPED }
    }

    private enum class LifecycleState {
        NEW,
        STARTING,
        RUNNING,
        STOPPING,
        STOPPED
    }

    private companion object {
        const val KEEP_ALIVE_CLOSE_TIMEOUT_MILLIS = 750L
    }
}
