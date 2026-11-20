package com.nezhahq.agent

import android.content.Context
import android.content.Intent
import com.nezhahq.agent.core.config.ConfigRepository
import com.nezhahq.agent.core.config.StorageStatus
import com.nezhahq.agent.grpc.ConnectionStateHolder
import com.nezhahq.agent.service.AgentServiceRuntimeFactory
import com.nezhahq.agent.service.AgentService
import com.nezhahq.agent.service.AgentServiceLifecycle
import com.nezhahq.agent.service.AndroidAgentServiceRuntimeFactory
import com.nezhahq.agent.service.LiveRemoteCapabilities
import com.nezhahq.agent.simulator.SimulatorSessionStore
import com.nezhahq.agent.simulator.SimulatorResetToken
import com.nezhahq.agent.util.ConfigurationReadiness
import com.nezhahq.agent.util.ConfigurationResetCoordinator
import com.nezhahq.agent.util.Logger
import com.nezhahq.agent.util.LocalDiagnostics
import com.nezhahq.agent.util.DataStoreConfigRepository
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * The application's object graph, assembled once in [NezhaAgentApplication].
 *
 * Hand-written on purpose: the graph is a handful of objects wired into three entry points (service,
 * view model, boot receiver), well below the point where an annotation processor earns its build
 * cost. Its providers map one-to-one onto `@Provides` should that change.
 */
class AppContainer internal constructor(
    context: Context,
    repository: ConfigRepository,
    internal val runtimeFactory: AgentServiceRuntimeFactory
) {
    constructor(context: Context) : this(
        context,
        DataStoreConfigRepository(context),
        AndroidAgentServiceRuntimeFactory(context.applicationContext)
    )

    private val appContext = context.applicationContext
    internal val liveRemoteCapabilities = LiveRemoteCapabilities(repository)
    val configRepository: ConfigRepository = liveRemoteCapabilities

    val localDiagnostics = LocalDiagnostics(directory = { File(appContext.noBackupFilesDir, "diagnostics") })

    init {
        Logger.diagnostics = localDiagnostics
    }

    /** First-load UI barrier; later recovery publishes a fresh cached repository snapshot. */
    internal val configurationReadiness = ConfigurationReadiness()

    /** Written by the running service, observed by the UI. */
    val connectionState = ConnectionStateHolder()

    /** Pending simulator cleanup survives replacement of the UI's ViewModel. */
    internal val simulatorSessions = SimulatorSessionStore()

    internal val agentLifecycle = AgentServiceLifecycle(onCleanupFailure = { failure ->
        Logger.e("AgentService: 停机清理未完成，阻止新连接并退避重试", failure)
    })
    private val resetScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var simulatorReset: SimulatorResetToken? = null
    internal val configurationReset = ConfigurationResetCoordinator(
        configRepository, resetScope,
        blockStarts = { blocked ->
            agentLifecycle.blockForReset(blocked)
            simulatorSessions.blockForReset(blocked)
            if (blocked) {
                simulatorReset = simulatorSessions.captureConfigurationReset()
                simulatorReset?.sessionId?.let(simulatorSessions::requestStop)
            }
        },
        stopAndAwait = {
            val stopped = agentLifecycle.requestStop {
                appContext.stopService(Intent(appContext, AgentService::class.java))
            }
            coroutineScope {
                awaitAll(
                    async { stopped.await() },
                    async(Dispatchers.IO) {
                        val terminated = simulatorReset?.sessionId?.let { simulatorSessions.stopAndAwaitTermination(it) }
                            ?: simulatorSessions.state.value.canStart
                        check(terminated) { "模拟器连接退出尚未确认" }
                    }
                )
            }
        },
        onResetApplied = { simulatorReset?.let(simulatorSessions::configurationResetApplied) }
    )

    /** Initializes encrypted storage and Root authorization off the main thread, then releases UI waiters. */
    fun initializeConfigurationStorage() {
        var status = StorageStatus.UNAVAILABLE
        try {
            status = configRepository.initializeStorage()
        } catch (failure: Throwable) {
            Logger.e("AppContainer: 配置存储初始化失败 (Error=${failure.javaClass.simpleName})")
        } finally {
            // The one statement that must run on every path, logging failures included: a waiter
            // that is never resumed is a UI stuck on its loading state for the life of the process.
            configurationReadiness.complete(status)
        }
    }
}

/** Reaches the container from any component holding a [Context]. */
val Context.appContainer: AppContainer
    get() = (applicationContext as NezhaAgentApplication).container
