package com.nezhahq.agent.util

import com.nezhahq.agent.core.config.ConfigRepository
import com.nezhahq.agent.core.config.ConfigurationSnapshot
import com.nezhahq.agent.core.config.loadConfigurationSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal data class ConfigurationResetState(
    val generation: Long = 0,
    val pending: Boolean = false,
    val working: Boolean = false,
    val clearingStorage: Boolean = false,
    val snapshot: ConfigurationSnapshot? = null,
    val error: String? = null
)

/** Application-owned reset transaction. A UI cancellation never releases either admission fence. */
internal class ConfigurationResetCoordinator(
    private val repository: ConfigRepository,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val blockStarts: (Boolean) -> Unit = {},
    private val stopAndAwait: suspend () -> Unit = {},
    private val onResetApplied: () -> Unit = {},
    private val stopTimeoutMillis: Long = 30_000
) {
    val access = ConfigurationAccessCoordinator()
    var state = ConfigurationResetState()
        private set
    private val observers = LinkedHashSet<(ConfigurationResetState) -> Unit>()
    private var prepare: (suspend () -> Unit)? = null
    private var applied: (() -> Unit)? = null

    fun observe(observer: (ConfigurationResetState) -> Unit): AutoCloseable {
        observers.add(observer)
        observer(state)
        return AutoCloseable { observers.remove(observer) }
    }

    fun request(beforeReset: suspend () -> Unit = {}, onApplied: () -> Unit = {}) {
        if (state.pending) { retry(); return }
        blockStarts(true)
        val generation = access.beginReset()
        prepare = beforeReset
        applied = onApplied
        publish(ConfigurationResetState(generation, pending = true))
        retry()
    }

    fun retry() {
        if (!state.pending || state.working) return
        publish(state.copy(working = true, clearingStorage = false, error = null))
        val generation = state.generation
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withTimeout(stopTimeoutMillis) {
                    prepare?.invoke()
                    prepare = null
                    access.awaitPreviousOperations(generation)
                    stopAndAwait()
                }
                publish(state.copy(clearingStorage = true))
                val snapshot = withContext(io) {
                    access.resetStorage(generation) {
                        check(repository.resetStorage()) { "配置存储重置失败" }
                        repository.loadConfigurationSnapshot().also { check(it.status.isUsable) { "重置后的配置不可用" } }
                    }
                }
                onResetApplied()
                applied?.invoke()
                applied = null
                blockStarts(false)
                access.finishReset(generation)
                publish(state.copy(pending = false, working = false, snapshot = snapshot))
            } catch (timeout: TimeoutCancellationException) {
                failed("退出等待超时，重置尚未完成，请重试；配置尚未清空")
            } catch (cancelled: CancellationException) {
                failed("重置尚未完成，请重试")
                throw cancelled
            } catch (failure: Exception) {
                val operation = if (state.clearingStorage) "配置存储重置失败，请重试" else "资源退出尚未确认，请重试重置"
                failed(SafeErrorText.display(operation, failure))
            }
        }
    }

    private fun failed(message: String) = publish(state.copy(working = false, error = message))

    private fun publish(next: ConfigurationResetState) {
        state = next
        observers.toList().forEach { it(next) }
    }
}
