package com.nezhahq.agent.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import com.nezhahq.agent.util.Logger
import java.io.File

/**
 * 这是一个为了提高保活优先级而存在的无障碍服务。
 * 只要用户在设置中开启该服务，Android 系统就会尽量不杀掉包含该服务的进程。
 */
class KeepAliveAccessibilityService : AccessibilityService() {

    sealed class ScreenshotSaveResult {
        data class Success(val path: String, val bytes: Long) : ScreenshotSaveResult()
        data class Failure(val reason: String, val allowFallback: Boolean = true) : ScreenshotSaveResult()
    }

    companion object {
        @Volatile
        private var activeService: KeepAliveAccessibilityService? = null

        suspend fun saveScreenshot(path: String): ScreenshotSaveResult {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                return ScreenshotSaveResult.Failure("无障碍截图仅支持 Android 11(API 30) 及以上系统")
            }

            val service = activeService
                ?: return ScreenshotSaveResult.Failure("无障碍服务未连接")

            return service.captureScreenshotToFile(File(path))
        }

        private const val SCREENSHOT_TIMEOUT_MS = 10_000L
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeService = this
        Logger.i("KeepAliveAccessibilityService: 无障碍保活服务已连接，提升保活等级")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 不做任何实质性的事件处理，纯粹用来"占坑"保活
    }

    override fun onInterrupt() {
        Logger.i("KeepAliveAccessibilityService: 无障碍服务被中断")
    }

    override fun onDestroy() {
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureScreenshotToFile(targetFile: File): ScreenshotSaveResult =
        awaitScreenshotWithTimeout(targetFile, SCREENSHOT_TIMEOUT_MS) { callback ->
            takeScreenshot(Display.DEFAULT_DISPLAY, ScreenshotDispatch.callbacks, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    callback.onSuccess(AndroidScreenshotFrame(screenshot))
                }

                override fun onFailure(errorCode: Int) {
                    callback.onFailure("无障碍截图失败: ${describeScreenshotError(errorCode)}")
                }
            })
        }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun describeScreenshotError(errorCode: Int): String {
        return when (errorCode) {
            ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "系统内部错误"
            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "截图过于频繁，请稍后重试"
            ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "无效显示器"
            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "无障碍截图权限不可用"
            ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "当前画面包含安全窗口，系统拒绝截图"
            else -> "错误码 $errorCode"
        }
    }
}
