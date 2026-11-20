package com.nezhahq.agent.service

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal interface OwnedScreenshotFrame : AutoCloseable {
    fun wrapHardwareBitmap(): OwnedScreenshotBitmap
    /** Implementations must make close idempotent, including repeated rejected callbacks. */
    override fun close()
}

internal interface OwnedScreenshotBitmap : AutoCloseable {
    fun softwareCopy(): OwnedScreenshotBitmap
    fun encodePng(output: OutputStream): Boolean
}

internal interface ScreenshotCallback {
    /** Each distinct frame transfers ownership, even after cancellation. Repeated references are allowed. */
    fun onSuccess(frame: OwnedScreenshotFrame)
    fun onFailure(reason: String)
}

/** No per-request thread or callback queue survives cancellation. Heavy work has one bounded slot. */
internal object ScreenshotDispatch {
    val callbacks = Executor { it.run() }
    val saves: Executor = ThreadPoolExecutor(
        0, 1, 30, TimeUnit.SECONDS, SynchronousQueue(),
        { task -> Thread(task, "screenshot-save").apply { isDaemon = true } }
    )
}

/** A process-wide lease matches the single save slot and also covers filesystem path aliases. */
internal object ScreenshotCommitGuard {
    private val lock = Any()
    private var owned = false

    fun isAvailable(): Boolean = synchronized(lock) { !owned }

    fun tryAcquire(): AutoCloseable? {
        synchronized(lock) {
            if (owned) return null
            owned = true
        }
        return object : AutoCloseable {
            private var closed = false
            override fun close() = synchronized(lock) {
                if (!closed) { closed = true; owned = false }
            }
        }
    }
}

internal fun acquireScreenshotFallback(
    failure: KeepAliveAccessibilityService.ScreenshotSaveResult.Failure
): AutoCloseable? = if (failure.allowFallback) ScreenshotCommitGuard.tryAcquire() else null

internal suspend fun awaitScreenshotWithTimeout(
    target: File,
    timeoutMillis: Long,
    saveExecutor: Executor = ScreenshotDispatch.saves,
    writer: ScreenshotFileWriter = ScreenshotFileWriter(),
    request: (ScreenshotCallback) -> Unit
): KeepAliveAccessibilityService.ScreenshotSaveResult =
    withTimeoutOrNull(timeoutMillis) { awaitScreenshot(target, saveExecutor, writer, request) }
        ?: KeepAliveAccessibilityService.ScreenshotSaveResult.Failure(
            "无障碍截图超时", allowFallback = ScreenshotCommitGuard.isAvailable()
        )

internal suspend fun awaitScreenshot(
    target: File,
    saveExecutor: Executor = ScreenshotDispatch.saves,
    writer: ScreenshotFileWriter = ScreenshotFileWriter(),
    request: (ScreenshotCallback) -> Unit
): KeepAliveAccessibilityService.ScreenshotSaveResult = suspendCancellableCoroutine { continuation ->
    val capture = ScreenshotCapture(target, saveExecutor, writer) { continuation.resume(it) }
    continuation.invokeOnCancellation { capture.cancel() }
    if (continuation.isActive) {
        try { request(capture) }
        catch (failure: Exception) { capture.onFailure(failure.message ?: "调用无障碍截图失败") }
    }
}

/** Cancellation changes memory only. A claimed commit finishes independently, outside all locks. */
internal class ScreenshotCapture(
    private val target: File,
    private val saveExecutor: Executor,
    private val writer: ScreenshotFileWriter,
    private val complete: (KeepAliveAccessibilityService.ScreenshotSaveResult) -> Unit
) : ScreenshotCallback {
    private enum class State { WAITING, SAVING, COMMITTING, ENDED }
    private val lock = Any()
    private var state = State.WAITING
    private var ownedFrame: OwnedScreenshotFrame? = null
    private var cancelled = false

    fun cancel() { synchronized(lock) {
        cancelled = true
        if (state != State.COMMITTING) state = State.ENDED
    } }

    override fun onSuccess(frame: OwnedScreenshotFrame) {
        val accepted = synchronized(lock) {
            // A repeated reference must not close a frame which the saving worker still owns.
            if (frame === ownedFrame) return
            if (state != State.WAITING) false else {
                ownedFrame = frame
                state = State.SAVING
                true
            }
        }
        if (!accepted) { frame.close(); return }
        try {
            saveExecutor.execute {
                val result = writer.write(frame, target, ::isSaving, ::commit)
                finish(State.SAVING, result)
            }
        } catch (_: RejectedExecutionException) {
            frame.close()
            finish(State.SAVING, KeepAliveAccessibilityService.ScreenshotSaveResult.Failure(
                "截图保存繁忙", allowFallback = false
            ))
        }
    }

    override fun onFailure(reason: String) {
        finish(State.WAITING, KeepAliveAccessibilityService.ScreenshotSaveResult.Failure(reason))
    }

    private fun isSaving() = synchronized(lock) { state == State.SAVING }

    private fun commit(action: () -> Unit): Boolean {
        val lease = synchronized(lock) {
            if (state != State.SAVING) return false
            val claim = ScreenshotCommitGuard.tryAcquire()
                ?: throw IOException("截图目标仍在处理中")
            state = State.COMMITTING
            claim
        }
        try {
            action()
            return true
        } finally {
            lease.close()
            synchronized(lock) { state = if (cancelled) State.ENDED else State.SAVING }
        }
    }

    private fun finish(expected: State, result: KeepAliveAccessibilityService.ScreenshotSaveResult) {
        val deliver = synchronized(lock) {
            if (state != expected) false else { state = State.ENDED; true }
        }
        if (deliver) complete(result)
    }
}

internal class ScreenshotFileWriter(
    private val openOutput: (File) -> OutputStream = { FileOutputStream(it) },
    private val rename: (File, File) -> Boolean = File::renameTo
) {
    /** Owns frame on entry, including every early return and exceptional path. */
    fun write(
        frame: OwnedScreenshotFrame,
        requestedTarget: File,
        isActive: () -> Boolean,
        commit: (() -> Unit) -> Boolean
    ): KeepAliveAccessibilityService.ScreenshotSaveResult {
        return try {
            frame.use {
                if (!isActive()) return cancelled()
                val target = requestedTarget.absoluteFile
                val parent = target.parentFile ?: throw IOException("截图目录无效")
                if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    throw IOException("无法创建截图目录")
                }
                frame.wrapHardwareBitmap().use { hardware ->
                    hardware.softwareCopy().use { software ->
                        if (!isActive()) return cancelled()
                        val staged = File.createTempFile(".nezha-screenshot-", ".png", parent)
                        try {
                            openOutput(staged).use { output ->
                                if (!software.encodePng(output)) throw IOException("PNG 编码失败")
                            }
                            val bytes = staged.length()
                            if (!commit {
                                if (!rename(staged, target)) throw IOException("无法提交截图文件")
                            }) return cancelled()
                            KeepAliveAccessibilityService.ScreenshotSaveResult.Success(target.path, bytes)
                        } finally { staged.delete() }
                    }
                }
            }
        } catch (failure: Exception) {
            KeepAliveAccessibilityService.ScreenshotSaveResult.Failure(failure.message ?: "保存截图失败")
        }
    }

    private fun cancelled() = KeepAliveAccessibilityService.ScreenshotSaveResult.Failure("截图请求已结束")
}
