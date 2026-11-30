package com.nezhahq.agent.service

import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

@RequiresApi(Build.VERSION_CODES.R)
internal class AndroidScreenshotFrame(
    private val buffer: HardwareBuffer,
    private val colorSpace: ColorSpace
) : OwnedScreenshotFrame {
    constructor(result: ScreenshotResult) : this(result.hardwareBuffer, result.colorSpace)

    private val closed = AtomicBoolean()

    override fun wrapHardwareBitmap(): OwnedScreenshotBitmap = AndroidScreenshotBitmap(
        Bitmap.wrapHardwareBuffer(buffer, colorSpace) ?: throw IOException("无法读取截图缓冲区")
    )

    override fun close() { if (closed.compareAndSet(false, true)) buffer.close() }
}

internal class AndroidScreenshotBitmap(val bitmap: Bitmap) : OwnedScreenshotBitmap {
    private val closed = AtomicBoolean()

    override fun softwareCopy(): OwnedScreenshotBitmap = AndroidScreenshotBitmap(
        bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: throw IOException("无法转换截图位图")
    )

    override fun encodePng(output: OutputStream) = bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)

    override fun close() { if (closed.compareAndSet(false, true)) bitmap.recycle() }
}
