package com.nezhahq.agent.collector

import android.os.SystemClock
import com.nezhahq.agent.util.Logger
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** EGL 可能一直卡在原生驱动里。整个进程只允许一个查询，调用者取消时仅取消等待。 */
internal class GpuHardwareInfoCache(
    private val query: () -> Pair<String, String>?,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
    private val retryDelayMillis: Long = 30_000L
) {
    @Volatile var cachedInfo: Pair<String, String>? = null
        private set
    private var inFlight: CompletableDeferred<Pair<String, String>?>? = null
    private var failedAt: Long? = null

    fun start() { startIfNeeded() }

    /** 等待首次成功。会话取消时停止等待，进程级查询和重试冷却继续有效。 */
    suspend fun awaitName(): String {
        while (true) {
            currentCoroutineContext().ensureActive()
            val info = startIfNeeded()?.await() ?: cachedInfo
            if (info != null) return info.first
            delay(synchronized(this) { remainingCooldownMillis() })
        }
    }

    private fun remainingCooldownMillis(): Long =
        failedAt?.let { (retryDelayMillis - (nowMillis() - it)).coerceAtLeast(0L) } ?: 0L

    @Synchronized
    private fun startIfNeeded(): CompletableDeferred<Pair<String, String>?>? {
        if (cachedInfo != null) return null
        inFlight?.let { return it }
        if (remainingCooldownMillis() > 0) return null

        val attempt = CompletableDeferred<Pair<String, String>?>()
        inFlight = attempt
        thread(name = "nezha-gpu-info", isDaemon = true) {
            val info = try {
                query()
            } catch (failure: Exception) {
                Logger.e("GPU 型号查询失败", failure)
                null
            } catch (failure: LinkageError) {
                Logger.e("GPU 驱动不可用", failure)
                null
            }
            synchronized(this) {
                cachedInfo = info
                if (info == null) failedAt = nowMillis()
                inFlight = null
            }
            attempt.complete(info)
        }
        return attempt
    }
}
