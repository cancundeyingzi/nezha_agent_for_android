package com.nezhahq.agent.service

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScreenshotCaptureTest {
    @get:Rule val files = TemporaryFolder()
    private val direct = Executor { it.run() }

    @Test fun timeoutThenLateSuccessOnlyReleasesBuffer() = runBlocking {
        lateinit var callback: ScreenshotCallback
        val saved = AtomicInteger()
        val target = File(files.root, "late.png")
        assertNull(withTimeoutOrNull(50) {
            awaitScreenshot(target, Executor { saved.incrementAndGet() }) { callback = it }
        })
        val frame = Frame()
        // Android still dispatches through this executor after the waiter has timed out.
        ScreenshotDispatch.callbacks.execute { callback.onSuccess(frame) }
        frame.assertClosed(0, 0)
        assertEquals(0, saved.get())
        assertFalse(target.exists())
    }

    @Test fun cancellationThenLateFailureDoesNotCompleteAgain() = runBlocking {
        lateinit var callback: ScreenshotCallback
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitScreenshot(File(files.root, "cancel.png"), direct) { callback = it }
            fail("Cancelled capture returned a result")
        }
        waiting.cancelAndJoin()
        repeat(2) { callback.onFailure("late") }
        val frame = Frame()
        callback.onSuccess(frame)
        frame.assertClosed(0, 0)
    }

    @Test fun directoryCreationFailureStillClosesFrameAndPreservesExistingFile() {
        val parent = files.newFile("blocked")
        parent.writeText("original")
        val frame = Frame()
        val result = write(frame, File(parent, "child.png"))
        assertTrue(result is KeepAliveAccessibilityService.ScreenshotSaveResult.Failure)
        assertEquals("original", parent.readText())
        frame.assertClosed(0, 0)
        assertNoStaging()
    }

    @Test fun hardwareWrappingFailureClosesOnlyFrame() {
        val frame = Frame(wrapFailure = true)
        assertFailureAndOriginalPreserved(frame)
        frame.assertClosed(0, 0)
    }

    @Test fun softwareConversionFailureClosesHardwareBitmapAndFrame() {
        val frame = Frame(copyFailure = true)
        assertFailureAndOriginalPreserved(frame)
        frame.assertClosed(1, 0)
    }

    @Test fun encoderFalseClosesAllResourcesAndKeepsOldTarget() {
        val frame = Frame(encode = { it.write(1); false })
        assertFailureAndOriginalPreserved(frame)
        frame.assertClosed(1, 1)
    }

    @Test fun encoderExceptionClosesAllResourcesAndKeepsOldTarget() {
        val frame = Frame(encode = { it.write(1); throw IOException("encoding") })
        assertFailureAndOriginalPreserved(frame)
        frame.assertClosed(1, 1)
    }

    @Test fun outputOpenFailureClosesAllResourcesAndRemovesStaging() {
        val frame = Frame()
        assertFailureAndOriginalPreserved(frame, ScreenshotFileWriter(openOutput = { throw IOException("open") }))
        frame.assertClosed(1, 1)
    }

    @Test fun outputWriteExceptionClosesAllResourcesAndRemovesStaging() {
        val frame = Frame()
        assertFailureAndOriginalPreserved(frame, ScreenshotFileWriter(openOutput = {
            object : OutputStream() { override fun write(value: Int) { throw IOException("write") } }
        }))
        frame.assertClosed(1, 1)
    }

    @Test fun outputCloseExceptionClosesAllResourcesAndDoesNotCommit() {
        val frame = Frame()
        assertFailureAndOriginalPreserved(frame, ScreenshotFileWriter(openOutput = {
            object : OutputStream() {
                override fun write(value: Int) = Unit
                override fun close() { throw IOException("close") }
            }
        }))
        frame.assertClosed(1, 1)
    }

    @Test fun renameFailureKeepsOldTargetAndClosesAllResources() {
        val frame = Frame()
        assertFailureAndOriginalPreserved(frame, ScreenshotFileWriter(rename = { _, _ -> false }))
        frame.assertClosed(1, 1)
    }

    @Test fun successfulCapturePublishesAndCompletesOnlyOnce() {
        val results = mutableListOf<KeepAliveAccessibilityService.ScreenshotSaveResult>()
        val target = File(files.root, "capture.png")
        val capture = ScreenshotCapture(target, direct, ScreenshotFileWriter(), results::add)
        val frame = Frame()
        capture.onSuccess(frame)
        capture.onFailure("duplicate")
        val duplicate = Frame()
        capture.onSuccess(duplicate)
        capture.cancel()
        assertEquals(1, results.size)
        val result = results.single() as KeepAliveAccessibilityService.ScreenshotSaveResult.Success
        assertEquals(target.absolutePath, result.path)
        assertEquals(3L, result.bytes)
        assertArrayEquals(byteArrayOf(1, 2, 3), target.readBytes())
        frame.assertClosed(1, 1)
        duplicate.assertClosed(0, 0)
        assertNoStaging()
    }

    @Test fun duplicateSuccessAndFailureDuringSaveDoNotStealOwnershipOrTerminateRequest() {
        var task: Runnable? = null
        val results = mutableListOf<KeepAliveAccessibilityService.ScreenshotSaveResult>()
        val capture = ScreenshotCapture(File(files.root, "capture.png"), Executor { task = it },
            ScreenshotFileWriter(), results::add)
        val first = Frame()
        val duplicate = Frame()
        capture.onSuccess(first)
        capture.onSuccess(duplicate)
        capture.onFailure("duplicate")
        assertTrue(results.isEmpty())
        assertEquals(0, first.closes.get())
        duplicate.assertClosed(0, 0)
        task!!.run()
        assertEquals(1, results.size)
        first.assertClosed(1, 1)
    }

    @Test fun firstFailureWinsAgainstDuplicateAndLateSuccess() {
        val results = mutableListOf<KeepAliveAccessibilityService.ScreenshotSaveResult>()
        val capture = ScreenshotCapture(File(files.root, "capture.png"), direct, ScreenshotFileWriter(), results::add)
        capture.onFailure("first")
        capture.onFailure("second")
        val frame = Frame()
        capture.onSuccess(frame)
        assertEquals(listOf(KeepAliveAccessibilityService.ScreenshotSaveResult.Failure("first")), results)
        frame.assertClosed(0, 0)
    }

    @Test fun repeatedAcceptedFrameCannotBeClosedBeforeOrAfterWorkerUsesIt() {
        var task: Runnable? = null
        val results = mutableListOf<KeepAliveAccessibilityService.ScreenshotSaveResult>()
        val capture = ScreenshotCapture(File(files.root, "capture.png"), Executor { task = it },
            ScreenshotFileWriter(), results::add)
        val frame = Frame()
        capture.onSuccess(frame)
        capture.onSuccess(frame)
        assertEquals(0, frame.closes.get())
        task!!.run()
        capture.onSuccess(frame)
        frame.assertClosed(1, 1)
        assertEquals(1, results.size)
    }

    @Test fun cancellationWhileSuccessIsHandedToWorkerSkipsConversionAndCompletion() {
        lateinit var capture: ScreenshotCapture
        var task: Runnable? = null
        val results = mutableListOf<KeepAliveAccessibilityService.ScreenshotSaveResult>()
        capture = ScreenshotCapture(File(files.root, "capture.png"), Executor {
            capture.cancel()
            task = it
        }, ScreenshotFileWriter(), results::add)
        val frame = Frame()
        capture.onSuccess(frame)
        task!!.run()
        frame.assertClosed(0, 0)
        assertTrue(results.isEmpty())
        assertNoStaging()
    }

    @Test fun rejectedSaveSlotReleasesFrameAndCompletesOnce() {
        val results = mutableListOf<KeepAliveAccessibilityService.ScreenshotSaveResult>()
        val capture = ScreenshotCapture(File(files.root, "capture.png"),
            Executor { throw RejectedExecutionException() }, ScreenshotFileWriter(), results::add)
        val frame = Frame()
        capture.onSuccess(frame)
        capture.onFailure("duplicate")
        frame.assertClosed(0, 0)
        assertEquals(1, results.size)
        assertTrue(results.single() is KeepAliveAccessibilityService.ScreenshotSaveResult.Failure)
    }

    @Test fun cancellationDuringEncodingReturnsBeforeWorkerAndNeverOverwritesFallback() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val target = files.newFile("capture.png").apply { writeText("original") }
        val frame = Frame(encode = {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            it.write(byteArrayOf(1, 2, 3)); true
        })
        val executor = Executor { task -> thread(isDaemon = true) {
            try { task.run() } finally { finished.complete(Unit) }
        }; Unit }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            awaitScreenshot(target, executor) {
                it.onSuccess(frame)
                it.onSuccess(frame)
            }
        }
        try {
            withTimeout(2_000) { entered.await(); waiting.cancelAndJoin() }
            assertFalse(finished.isCompleted)
            assertEquals("original", target.readText())
            target.writeText("root fallback")
            release.countDown()
            withTimeout(2_000) { finished.await() }
            assertEquals("root fallback", target.readText())
            frame.assertClosed(1, 1)
            assertNoStaging()
        } finally { release.countDown(); waiting.cancelAndJoin() }
    }

    @Test fun requestExceptionCompletesFailureWithoutOwningResources() = runBlocking {
        val result = awaitScreenshot(File(files.root, "capture.png"), direct) { throw SecurityException("denied") }
        assertEquals(KeepAliveAccessibilityService.ScreenshotSaveResult.Failure("denied"), result)
    }

    @Test fun blockedCancelledEncoderKeepsTheSingleSaveSlotAndRejectsOtherFramesWithoutQueueing() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val first = Frame(encode = {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            it.write(1)
            true
        }, afterClose = { closed.complete(Unit) })
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitScreenshot(File(files.root, "first.png")) { it.onSuccess(first) }
        }
        try {
            withTimeout(2_000) { entered.await(); waiting.cancelAndJoin() }
            repeat(3) { index ->
                val rejected = Frame()
                val result = withTimeout(1_000) {
                    awaitScreenshot(File(files.root, "rejected-$index.png")) { it.onSuccess(rejected) }
                }
                assertEquals(KeepAliveAccessibilityService.ScreenshotSaveResult.Failure("截图保存繁忙", false), result)
                rejected.assertClosed(0, 0)
            }
            assertFalse(closed.isCompleted)
            release.countDown()
            withTimeout(2_000) { closed.await() }
            first.assertClosed(1, 1)
            assertFalse(File(files.root, "first.png").exists())
            assertNoStaging()
        } finally { release.countDown(); waiting.cancelAndJoin() }
    }

    @Test fun blockedCommitDoesNotDelayTimeoutAndRejectsFallbackUntilRenameFinishes() = runBlocking {
        val target = File(files.root, "capture.png")
        val entered = CompletableDeferred<Unit>()
        val cleaned = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val frame = Frame(afterClose = { cleaned.complete(Unit) })
        val writer = ScreenshotFileWriter(rename = { source, destination ->
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            source.renameTo(destination)
        })
        val started = System.nanoTime()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            awaitScreenshotWithTimeout(target, 150, writer = writer) { it.onSuccess(frame) }
        }
        try {
            withTimeout(2_000) { entered.await() }
            val timeout = withTimeout(2_000) { waiting.await() } as KeepAliveAccessibilityService.ScreenshotSaveResult.Failure
            assertTrue("Timeout waited for rename", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
            assertFalse(timeout.allowFallback)
            assertFalse(cleaned.isCompleted)
            assertNull(acquireScreenshotFallback(timeout))
            // An independent command with an ordinary failure also cannot write this target yet.
            assertNull(acquireScreenshotFallback(KeepAliveAccessibilityService.ScreenshotSaveResult.Failure("unavailable")))
            val rejected = Frame()
            val busy = awaitScreenshot(target) { it.onSuccess(rejected) } as KeepAliveAccessibilityService.ScreenshotSaveResult.Failure
            assertFalse(busy.allowFallback)
            assertNull(acquireScreenshotFallback(busy))
            rejected.assertClosed(0, 0)
            assertFalse(target.exists())
            release.countDown()
            withTimeout(2_000) { cleaned.await() }
            frame.assertClosed(1, 1)
            assertArrayEquals(byteArrayOf(1, 2, 3), target.readBytes())
            val next = checkNotNull(acquireScreenshotFallback(
                KeepAliveAccessibilityService.ScreenshotSaveResult.Failure("next")))
            next.use { target.writeText("next fallback") }
            assertEquals("next fallback", target.readText())
            assertNoStaging()
        } finally {
            release.countDown()
            waiting.cancelAndJoin()
            withTimeout(6_000) { cleaned.await() }
        }
    }

    @Test fun fallbackLeasePreventsConcurrentAccessibilityCommitAndIsReleasedAfterUse() {
        val target = File(files.root, "capture.png").apply { writeText("old") }
        val failure = KeepAliveAccessibilityService.ScreenshotSaveResult.Failure("unavailable")
        val lease = checkNotNull(acquireScreenshotFallback(failure))
        val results = mutableListOf<KeepAliveAccessibilityService.ScreenshotSaveResult>()
        val frame = Frame()
        lease.use {
            val capture = ScreenshotCapture(target, direct, ScreenshotFileWriter(), results::add)
            capture.onSuccess(frame)
            assertTrue(results.single() is KeepAliveAccessibilityService.ScreenshotSaveResult.Failure)
            assertEquals("old", target.readText())
            target.writeText("root fallback")
            assertNull(acquireScreenshotFallback(failure))
        }
        frame.assertClosed(1, 1)
        assertEquals("root fallback", target.readText())
        checkNotNull(acquireScreenshotFallback(failure)).close()
        assertNoStaging()
    }

    @Test fun globalFallbackLeaseCannotBeAcquiredTwiceAndNeverOverridesExplicitRefusal() {
        val failure = KeepAliveAccessibilityService.ScreenshotSaveResult.Failure("unavailable")
        assertNull(acquireScreenshotFallback(failure.copy(allowFallback = false)))
        val lease = checkNotNull(acquireScreenshotFallback(failure))
        try { assertNull(acquireScreenshotFallback(failure)) }
        finally { lease.close(); lease.close() }
        checkNotNull(acquireScreenshotFallback(failure)).close()
    }

    @Test fun failedCommitReleasesLeaseBeforeCallerAttemptsFallback() {
        val frame = Frame()
        val results = mutableListOf<KeepAliveAccessibilityService.ScreenshotSaveResult>()
        val capture = ScreenshotCapture(File(files.root, "capture.png"), direct,
            ScreenshotFileWriter(rename = { _, _ -> throw IOException("rename") }), results::add)
        capture.onSuccess(frame)
        frame.assertClosed(1, 1)
        val failure = results.single() as KeepAliveAccessibilityService.ScreenshotSaveResult.Failure
        checkNotNull(acquireScreenshotFallback(failure)).close()
        assertNoStaging()
    }

    private fun write(frame: Frame, target: File, writer: ScreenshotFileWriter = ScreenshotFileWriter()) =
        writer.write(frame, target, { true }, { it(); true })

    private fun assertFailureAndOriginalPreserved(frame: Frame, writer: ScreenshotFileWriter = ScreenshotFileWriter()) {
        val target = File(files.root, "capture.png").apply { writeText("original") }
        assertTrue(write(frame, target, writer) is KeepAliveAccessibilityService.ScreenshotSaveResult.Failure)
        assertEquals("original", target.readText())
        assertNoStaging()
    }

    private fun assertNoStaging() = assertTrue(files.root.listFiles()!!.none { it.name.startsWith(".nezha-screenshot-") })

    private class Frame(
        private val wrapFailure: Boolean = false,
        private val copyFailure: Boolean = false,
        private val encode: (OutputStream) -> Boolean = { it.write(byteArrayOf(1, 2, 3)); true },
        private val afterClose: () -> Unit = {}
    ) : OwnedScreenshotFrame {
        val closes = AtomicInteger()
        val hardwareCloses = AtomicInteger()
        val softwareCloses = AtomicInteger()
        override fun close() {
            check(closes.incrementAndGet() == 1) { "frame double close" }
            afterClose()
        }
        override fun wrapHardwareBitmap(): OwnedScreenshotBitmap {
            if (wrapFailure) throw IOException("wrap")
            return object : OwnedScreenshotBitmap {
                override fun close() { check(hardwareCloses.incrementAndGet() == 1) { "hardware double close" } }
                override fun encodePng(output: OutputStream): Boolean = error("Hardware bitmap must not encode")
                override fun softwareCopy(): OwnedScreenshotBitmap {
                    if (copyFailure) throw IOException("copy")
                    return object : OwnedScreenshotBitmap {
                        override fun close() { check(softwareCloses.incrementAndGet() == 1) { "software double close" } }
                        override fun softwareCopy(): OwnedScreenshotBitmap = error("Already software")
                        override fun encodePng(output: OutputStream) = encode(output)
                    }
                }
            }
        }
        fun assertClosed(hardware: Int, software: Int) {
            assertEquals(1, closes.get())
            assertEquals(hardware, hardwareCloses.get())
            assertEquals(software, softwareCloses.get())
        }
    }
}
