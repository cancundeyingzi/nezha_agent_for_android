package com.nezhahq.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.nezhahq.agent.R
import com.nezhahq.agent.appContainer
import com.nezhahq.agent.mcp.transport.hasPendingHelperShutdown
import com.nezhahq.agent.util.Logger
import com.nezhahq.agent.util.RootShell
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Android lifecycle, foreground notification, and reload-command adapter.
 *
 * Business work and resource ownership live in an [AgentRuntime] instance.
 */
class AgentService : Service() {
    private val notificationHandler = Handler(Looper.getMainLooper())
    private val notificationSession = ServiceNotificationSession(
        postToMain = { update ->
            // startForeground still runs immediately. On Android 12+ avoid racing its
            // deferred publication with multiple notify() calls during a rapid restart.
            val delayMs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 250L else 0L
            check(notificationHandler.postDelayed({ update() }, delayMs)) {
                "The main looper rejected a notification update."
            }
        },
        publish = { statusText ->
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, createNotification(statusText))
        },
        stopForeground = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        },
        cancelNotification = { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) },
        onFailure = { operation, failure ->
            Logger.e("AgentService: notification $operation failed", failure)
        }
    )
    private val commandJob = SupervisorJob()
    private val commandScope = CoroutineScope(
        Dispatchers.IO +
            commandJob +
            CoroutineExceptionHandler { _, throwable ->
                Logger.e("AgentService: reload worker failed", throwable)
            }
    )

    private lateinit var runtimeController: AgentRuntimeController
    private lateinit var commandProcessor: AgentConfigCommandProcessor
    private lateinit var lifecycle: AgentServiceLifecycle
    private lateinit var session: AgentServiceLifecycle.Session
    private var acceptedCommand = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AgentServiceRunningState.onCreated()
        // Built before startForeground so onDestroy always finds initialized collaborators.
        val container = applicationContext.appContainer
        lifecycle = container.agentLifecycle
        session = lifecycle.onCreated()
        val connectionState = container.connectionState
        runtimeController = AgentRuntimeController(
            factory = AgentRuntimeFactory { config ->
                container.runtimeFactory.create(config, connectionState, ::updateNotification)
            },
            applyPrivilegedAccess = RootShell::configureAuthorization,
            finalCleanup = RootShell::shutdown,
            onFinalCleanupComplete = {
                Logger.i("AgentService: process-owned RootShell resources closed.")
            },
            onTeardownFailure = { failure ->
                Logger.e("AgentService: 旧运行时清理未完成，保留实例等待重试", failure)
            }
        )
        commandProcessor = AgentConfigCommandProcessor(
            scope = commandScope,
            repository = container.configRepository,
            controller = runtimeController,
            ioDispatcher = Dispatchers.IO,
            onConfigurationUnusable = { failure ->
                Logger.e("AgentService: 连接配置不可用，服务停止，等待用户修正配置", failure)
                updateNotification("连接配置无效或不可用，服务已停止")
            },
            onRuntimeUnavailable = { failure, retryDelayMillis ->
                val retrySeconds = retryDelayMillis / MILLIS_PER_SECOND
                Logger.e("AgentService: 连接暂不可用，$retrySeconds 秒后重试", failure)
                updateNotification(if (failure.hasPendingHelperShutdown()) {
                    "旧 MCP 任务退出尚未确认，$retrySeconds 秒后重试；授权失效时请恢复原授权"
                } else {
                    "连接暂不可用，$retrySeconds 秒后重试"
                })
            },
            onReloadRejected = { failure ->
                Logger.e("AgentService: 重载被拒绝，继续使用当前连接", failure)
                updateNotification("重载失败，继续使用当前连接")
            },
            awaitPreviousShutdown = lifecycle::awaitPreviousShutdown,
            stopForUnusableConfiguration = { stopSelf() }
        )
        createNotificationChannel()
        startAgentForeground("正在读取连接配置...")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val commandId = intent?.getLongExtra(EXTRA_COMMAND_ID, 0L)
        if (!lifecycle.acceptsCommand(session, commandId)) {
            if (acceptedCommand) return START_STICKY
            stopSelf(startId)
            return START_NOT_STICKY
        }
        acceptedCommand = true
        val decision = AgentServiceCommandPolicy.decide(intent?.action)
        when (decision.command) {
            AgentServiceCommand.START_OR_RELOAD,
            AgentServiceCommand.RECOVER_LATEST -> commandProcessor.requestReload()
            AgentServiceCommand.REFRESH_CAPABILITIES -> commandProcessor.requestCapabilityRefresh()
            AgentServiceCommand.IGNORE ->
                Logger.i("AgentService: ignored unknown action")
        }
        return decision.startResult
    }

    /**
     * Hands teardown to the application lifecycle owner instead of blocking the main thread.
     *
     * Joining stream sessions can take arbitrarily long because their socket reads do not observe
     * coroutine cancellation; the gate keeps the next runtime from starting until this finishes.
     *
     * Closing the processor first cancels its worker, so a reload waiting on the gate unblocks
     * instead of waiting for the shutdown it is itself part of.
     */
    override fun onDestroy() {
        // Lifecycle callbacks and notification publication run on main. Fence this instance and
        // remove its foreground notification before publishing stopped or starting async teardown.
        notificationSession.close()
        notificationHandler.removeCallbacksAndMessages(null)
        AgentServiceRunningState.onDestroyed()
        val processor = commandProcessor
        val controller = runtimeController
        val scope = commandScope
        processor.cancel()
        lifecycle.onDestroyed(session) {
            try {
                processor.close()
                controller.stop()
            } finally {
                scope.cancel()
            }
        }
        super.onDestroy()
    }

    private fun startAgentForeground(statusText: String) {
        when {
            Build.VERSION.SDK_INT >= 34 -> {
                @Suppress("InlinedApi")
                startForeground(
                    NOTIFICATION_ID,
                    createNotification(statusText),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                startForeground(
                    NOTIFICATION_ID,
                    createNotification(statusText),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            }
            else -> startForeground(NOTIFICATION_ID, createNotification(statusText))
        }
    }

    /** Idempotent, but called once from [onCreate] rather than on every status change. */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Nezha Agent Status",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun createNotification(statusText: String): Notification =
        NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Nezha Agent Running")
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_notification)
            .build()

    private fun updateNotification(statusText: String) = notificationSession.update(statusText)

    companion object {
        const val ACTION_START_OR_RELOAD =
            "com.nezhahq.agent.action.START_OR_RELOAD"
        const val ACTION_REFRESH_CAPABILITIES =
            "com.nezhahq.agent.action.REFRESH_CAPABILITIES"

        private const val NOTIFICATION_CHANNEL_ID = "nezha_agent_service"
        private const val NOTIFICATION_ID = 1001
        private const val MILLIS_PER_SECOND = 1_000L
        private const val EXTRA_COMMAND_ID = "com.nezhahq.agent.extra.COMMAND_ID"

        fun startOrReload(context: Context) = send(context, ACTION_START_OR_RELOAD)

        /**
         * Applies changed remote capability grants to the live runtime without reconnecting.
         *
         * Returns false when no service instance is running, in which case the next start already
         * picks the grants up from storage.
         */
        fun requestCapabilityRefreshIfRunning(context: Context): Boolean =
            send(context, ACTION_REFRESH_CAPABILITIES, requireRunning = true)

        private fun send(context: Context, action: String, requireRunning: Boolean = false): Boolean =
            context.appContainer.agentLifecycle.start(requireRunning) { commandId ->
                val intent = Intent(context, AgentService::class.java).setAction(action)
                    .putExtra(EXTRA_COMMAND_ID, commandId)
                val component = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                component != null
            }
    }
}
