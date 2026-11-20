package com.nezhahq.agent.device

import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.Process
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.nezhahq.agent.service.AndroidScreenshotBitmap
import com.nezhahq.agent.service.AndroidScreenshotFrame
import com.nezhahq.agent.service.KeepAliveAccessibilityService.ScreenshotSaveResult
import com.nezhahq.agent.service.OwnedScreenshotBitmap
import com.nezhahq.agent.service.OwnedScreenshotFrame
import com.nezhahq.agent.service.ScreenshotCallback
import com.nezhahq.agent.service.ScreenshotCapture
import com.nezhahq.agent.service.ScreenshotDispatch
import com.nezhahq.agent.service.ScreenshotFileWriter
import com.nezhahq.agent.service.awaitScreenshot
import com.nezhahq.agent.service.awaitScreenshotWithTimeout
import com.nezhahq.agent.service.acquireScreenshotFallback
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic buffers only: no accessibility permission and no screen capture, even on failure. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ScreenshotResourceRegressionTest {
    @Test fun realHardwareAndSoftwareBitmapsProducePngAndReplaceOldTarget() = inDirectory { directory ->
        val target = File(directory, "capture.png").apply { writeText("old") }
        val frame = Frame()
        try {
            val result = write(frame, target)
            assertTrue("$result", result is ScreenshotSaveResult.Success)
            assertEquals(target.length(), (result as ScreenshotSaveResult.Success).bytes)
            val decoded = checkNotNull(BitmapFactory.decodeFile(target.path))
            try { assertEquals(8, decoded.width); assertEquals(8, decoded.height) }
            finally { decoded.recycle() }
            frame.assertReleased(1, 1)
            assertNoStaging(directory)
        } finally { frame.cleanup() }
    }

    @Test fun mkdirFailureClosesRealHardwareBufferBeforeWrappingBitmap() = inDirectory { directory ->
        val parent = File(directory, "blocked").apply { writeText("original") }
        val frame = Frame()
        try {
            assertTrue(write(frame, File(parent, "capture.png")) is ScreenshotSaveResult.Failure)
            frame.assertReleased(0, 0)
            assertEquals("original", parent.readText())
        } finally { frame.cleanup() }
    }

    @Test fun conversionFailureRecyclesRealHardwareBitmapAndClosesBuffer() = inDirectory { directory ->
        val frame = Frame(copyFailure = true)
        try {
            assertTrue(write(frame, File(directory, "capture.png")) is ScreenshotSaveResult.Failure)
            frame.assertReleased(1, 0)
            assertNoStaging(directory)
        } finally { frame.cleanup() }
    }

    @Test fun pngFalseAndExceptionReleaseRealBitmapsAndPreserveOldTarget() = inDirectory { directory ->
        for (throws in listOf(false, true)) {
            val target = File(directory, "capture.png").apply { writeText("original") }
            val frame = Frame(encode = { _, output ->
                output.write(byteArrayOf(1, 2, 3))
                if (throws) throw IOException("synthetic encoder failure")
                false
            })
            try {
                assertTrue(write(frame, target) is ScreenshotSaveResult.Failure)
                frame.assertReleased(1, 1)
                assertEquals("original", target.readText())
                assertNoStaging(directory)
            } finally { frame.cleanup() }
        }
    }

    @Test fun realPngOutputFailureReleasesBitmapsWithoutTruncatingTarget() = inDirectory { directory ->
        val target = File(directory, "capture.png").apply { writeText("original") }
        val frame = Frame()
        val writer = ScreenshotFileWriter(openOutput = { staged ->
            val file = FileOutputStream(staged)
            object : OutputStream() {
                override fun write(value: Int) { file.write(value); throw IOException("synthetic I/O failure") }
                override fun close() = file.close()
            }
        })
        try {
            assertTrue(write(frame, target, writer) is ScreenshotSaveResult.Failure)
            frame.assertReleased(1, 1)
            assertEquals("original", target.readText())
            assertNoStaging(directory)
        } finally { frame.cleanup() }
    }

    @Test fun timeoutThenLateSuccessClosesRealBufferWithoutCreatingAnyBitmap() = inDirectory { directory -> runBlocking {
        lateinit var callback: ScreenshotCallback
        val target = File(directory, "capture.png")
        assertNull(withTimeoutOrNull(50) { awaitScreenshot(target) { callback = it } })
        val frame = Frame()
        try {
            ScreenshotDispatch.callbacks.execute { callback.onSuccess(frame) }
            callback.onFailure("late duplicate failure")
            frame.assertReleased(0, 0)
            assertFalse(target.exists())
            assertNoStaging(directory)
        } finally { frame.cleanup() }
    } }

    @Test fun cancellationDuringRealPngSaveCannotOverwriteTheFallbackFile() = inDirectory { directory -> runBlocking {
        val target = File(directory, "capture.png").apply { writeText("original") }
        val entered = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val frame = Frame(encode = { bitmap, output ->
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS))
            bitmap.encodePng(output)
        })
        val executor = Executor { task -> thread(isDaemon = true) {
            try { task.run() } finally { finished.complete(Unit) }
        }; Unit }
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            awaitScreenshot(target, executor) { it.onSuccess(frame) }
        }
        try {
            withTimeout(3_000) { entered.await(); request.cancelAndJoin() }
            assertFalse(finished.isCompleted)
            target.writeText("root fallback")
            release.countDown()
            withTimeout(5_000) { finished.await() }
            frame.assertReleased(1, 1)
            assertEquals("root fallback", target.readText())
            assertNoStaging(directory)
        } finally {
            release.countDown()
            request.cancelAndJoin()
            withTimeout(12_000) { finished.await() }
            frame.cleanup()
        }
    } }

    @Test fun duplicateCallbackAndHandoffCancellationCloseBothRealBuffersOnce() = inDirectory { directory ->
        var task: Runnable? = null
        val results = mutableListOf<ScreenshotSaveResult>()
        val capture = ScreenshotCapture(File(directory, "capture.png"), Executor { task = it },
            ScreenshotFileWriter(), results::add)
        val first = Frame()
        val duplicate = Frame()
        try {
            capture.onSuccess(first)
            capture.onSuccess(first)
            capture.onSuccess(duplicate)
            capture.onFailure("duplicate")
            capture.cancel()
            task!!.run()
            first.assertReleased(0, 0)
            duplicate.assertReleased(0, 0)
            assertTrue(results.isEmpty())
            assertNoStaging(directory)
        } finally { first.cleanup(); duplicate.cleanup() }
    }

    @Test fun blockedRenameDoesNotHoldTimeoutThreadAndPreventsFallbackUntilCommitEnds() = inDirectory { directory -> runBlocking {
        val target = File(directory, "capture.png")
        val entered = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val frame = Frame()
        val writer = ScreenshotFileWriter(rename = { source, destination ->
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS))
            source.renameTo(destination)
        })
        val executor = Executor { task -> thread(isDaemon = true) {
            try { task.run() } finally { finished.complete(Unit) }
        }; Unit }
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            awaitScreenshotWithTimeout(target, 2_000, executor, writer) { it.onSuccess(frame) }
        }
        try {
            withTimeout(3_000) { entered.await() }
            val failure = withTimeout(3_000) { request.await() } as ScreenshotSaveResult.Failure
            assertFalse(failure.allowFallback)
            assertFalse(finished.isCompleted)
            assertNull(acquireScreenshotFallback(failure))
            assertNull(acquireScreenshotFallback(ScreenshotSaveResult.Failure("independent request")))
            assertFalse(target.exists())
            release.countDown()
            withTimeout(5_000) { finished.await() }
            frame.assertReleased(1, 1)
            val decoded = checkNotNull(BitmapFactory.decodeFile(target.path))
            try { assertEquals(8, decoded.width) } finally { decoded.recycle() }
            checkNotNull(acquireScreenshotFallback(ScreenshotSaveResult.Failure("next request"))).use {
                target.writeText("next fallback")
            }
            assertEquals("next fallback", target.readText())
            assertNoStaging(directory)
        } finally {
            release.countDown()
            request.cancelAndJoin()
            withTimeout(12_000) { finished.await() }
            frame.cleanup()
        }
    } }

    private fun inDirectory(action: (File) -> Unit) {
        assertTrue("Must run as an ordinary application UID", Process.myUid() >= 10_000)
        assertTrue(deviceApplication.packageName.endsWith(".r1test"))
        val directory = File(deviceApplication.cacheDir, "screenshot-regression-${UUID.randomUUID()}")
        check(directory.mkdir())
        try { action(directory) } finally { assertTrue(directory.deleteRecursively()) }
    }

    private fun write(frame: Frame, target: File, writer: ScreenshotFileWriter = ScreenshotFileWriter()) =
        writer.write(frame, target, { true }, { it(); true })

    private fun assertNoStaging(directory: File) =
        assertTrue(directory.listFiles()!!.none { it.name.startsWith(".nezha-screenshot-") })

    @RequiresApi(30)
    private class Frame(
        private val copyFailure: Boolean = false,
        private val encode: (AndroidScreenshotBitmap, OutputStream) -> Boolean = { bitmap, out -> bitmap.encodePng(out) }
    ) : OwnedScreenshotFrame {
        private val buffer = HardwareBuffer.create(8, 8, HardwareBuffer.RGBA_8888, 1,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT)
        private val delegate = AndroidScreenshotFrame(buffer, ColorSpace.get(ColorSpace.Named.SRGB))
        private var hardware: AndroidScreenshotBitmap? = null
        private var software: AndroidScreenshotBitmap? = null
        private var closes = 0
        private var hardwareCloses = 0
        private var softwareCloses = 0

        override fun close() { closes++; delegate.close() }
        override fun wrapHardwareBitmap(): OwnedScreenshotBitmap {
            val wrapped = delegate.wrapHardwareBitmap() as AndroidScreenshotBitmap
            hardware = wrapped
            return object : OwnedScreenshotBitmap by wrapped {
                override fun close() { hardwareCloses++; wrapped.close() }
                override fun softwareCopy(): OwnedScreenshotBitmap {
                    if (copyFailure) throw IOException("synthetic conversion failure")
                    val copied = wrapped.softwareCopy() as AndroidScreenshotBitmap
                    software = copied
                    return object : OwnedScreenshotBitmap by copied {
                        override fun close() { softwareCloses++; copied.close() }
                        override fun encodePng(output: OutputStream) = encode(copied, output)
                    }
                }
            }
        }

        fun assertReleased(expectedHardware: Int, expectedSoftware: Int) {
            assertEquals(1, closes)
            assertTrue(buffer.isClosed)
            assertEquals(expectedHardware, hardwareCloses)
            assertEquals(expectedSoftware, softwareCloses)
            hardware?.let { assertTrue(it.bitmap.isRecycled) }
            software?.let { assertTrue(it.bitmap.isRecycled) }
        }

        fun cleanup() { software?.close(); hardware?.close(); delegate.close() }
    }
}
