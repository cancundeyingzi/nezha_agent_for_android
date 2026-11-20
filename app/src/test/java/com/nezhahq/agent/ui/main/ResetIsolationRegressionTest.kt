package com.nezhahq.agent.ui.main

import com.nezhahq.agent.SilentLoggerRule
import com.nezhahq.agent.core.config.StorageStatus
import com.nezhahq.agent.ui.UiEvents
import com.nezhahq.agent.ui.UiEvent
import com.nezhahq.agent.util.ConfigurationReadiness
import com.nezhahq.agent.util.ConfigurationResetCoordinator
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ResetIsolationRegressionTest {
    @get:Rule val logger = SilentLoggerRule()

    private class PausableIo : CoroutineDispatcher() {
        var paused = false
        private val queue = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (paused) queue.add(block) else Dispatchers.IO.dispatch(context, block)
        }
        fun executeQueuedIo() = checkNotNull(queue.poll(5, TimeUnit.SECONDS)).run()
    }

    @Test fun aWriteAcceptedBeforeSharedResetMustNotRestoreTheRetiredSecretAndRootGrant() = runBlocking {
        val repository = ControllerRepository().apply {
            snapshot = snapshot.copy(connection = snapshot.connection.copy(secret = "retired-secret", rootMode = true))
        }
        val io = PausableIo()
        val resets = ConfigurationResetCoordinator(repository, this, io = Dispatchers.Unconfined)
        val readiness = ConfigurationReadiness().also { it.complete(StorageStatus.READY) }
        val oldUi = UiConfigurationCoordinator(this, repository, readiness, UiEvents(), io = io, resets = resets)
        oldUi.initialize()
        oldUi.awaitIdle()
        val oldDraft = repository.snapshot.connection
        // A new screen observes storage failure while an older screen still holds READY.
        repository.status = StorageStatus.UNAVAILABLE
        val resetUi = UiConfigurationCoordinator(this, repository, readiness, UiEvents(),
            io = Dispatchers.Unconfined, resets = resets)
        resetUi.initialize()
        resetUi.awaitIdle()
        assertFalse(resetUi.state.value.storageAvailable)
        assertTrue(oldUi.state.value.canPersist)
        io.paused = true
        var oldCallbacks = 0
        oldUi.saveConnection(oldDraft, { oldCallbacks++ }, { oldCallbacks++ })
        assertTrue(oldUi.state.value.writing)
        resetUi.reset()
        assertFalse(resets.state.pending)
        assertEquals("", repository.snapshot.connection.secret)
        io.executeQueuedIo()
        yield()
        oldUi.awaitIdle()
        assertFalse("a pre-reset write restored the Root grant", repository.snapshot.connection.rootMode)
        assertEquals("a pre-reset write restored the secret", "", repository.snapshot.connection.secret)
        assertEquals("obsolete writes must never reach storage", 0, repository.writes.get())
        assertEquals("obsolete callbacks must not affect a new start", 0, oldCallbacks)
    }

    @Test fun aRecoverySnapshotReadBeforeSharedResetMustNotRefillTheRetiredFields() = runBlocking {
        val repository = ControllerRepository().apply {
            status = StorageStatus.UNAVAILABLE
            snapshot = snapshot.copy(connection = snapshot.connection.copy(secret = "retired-secret", rootMode = true))
        }
        val io = PausableIo()
        val resets = ConfigurationResetCoordinator(repository, this, io = Dispatchers.Unconfined)
        val readiness = ConfigurationReadiness().also { it.complete(StorageStatus.READY) }
        val oldUi = UiConfigurationCoordinator(this, repository, readiness, UiEvents(), io = io, resets = resets)
        val resetUi = UiConfigurationCoordinator(this, repository, readiness, UiEvents(),
            io = Dispatchers.Unconfined, resets = resets)
        oldUi.initialize()
        resetUi.initialize()
        oldUi.awaitIdle()
        resetUi.awaitIdle()
        repository.status = StorageStatus.READY
        io.paused = true
        oldUi.retry()
        io.executeQueuedIo() // Capture the old snapshot; its UI continuation is still queued.
        resetUi.reset()
        assertFalse(resets.state.pending)
        assertEquals("", oldUi.state.value.connection.secret)
        yield()
        oldUi.awaitIdle()
        assertFalse("late recovery restored the Root draft", oldUi.state.value.connection.rootMode)
        assertEquals("late recovery restored the secret draft", "", oldUi.state.value.connection.secret)
    }

    @Test fun resetWaitsForAnExecutingWriteBeforeStoppingAndClearingStorage() = runBlocking {
        val repository = ControllerRepository()
        var stopCalls = 0
        val resets = ConfigurationResetCoordinator(repository, this, io = Dispatchers.Unconfined,
            stopAndAwait = { stopCalls++ })
        val readiness = ConfigurationReadiness().also { it.complete(StorageStatus.READY) }
        val writer = UiConfigurationCoordinator(this, repository, readiness, UiEvents(), resets = resets)
        val resetUi = UiConfigurationCoordinator(this, repository, readiness, UiEvents(),
            io = Dispatchers.Unconfined, resets = resets)
        writer.initialize(); resetUi.initialize()
        writer.awaitIdle(); resetUi.awaitIdle()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        repository.saveConnectionHook = {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            Result.success(Unit)
        }
        try {
            writer.saveConnection(repository.snapshot.connection.copy(secret = "retired-secret", rootMode = true),
                { fail("obsolete write callback") }, { fail("obsolete failure callback") })
            withTimeout(5_000) { entered.await() }
            resetUi.reset()
            assertTrue(resets.state.pending)
            assertTrue(resets.state.working)
            assertEquals(0, stopCalls)
            assertEquals(0, repository.resets.get())
        } finally { release.countDown() }
        resetUi.awaitIdle()
        assertEquals(1, stopCalls)
        assertEquals(1, repository.resets.get())
        assertEquals("", repository.snapshot.connection.secret)
        assertFalse(repository.snapshot.connection.rootMode)
    }

    @Test fun failedResetAndItsRetryKeepOldQueuedWritesInvalidAndAcceptNewWritesAfterSuccess() = runBlocking {
        val repository = ControllerRepository().apply { resetSucceeds = false }
        val io = PausableIo()
        val resets = ConfigurationResetCoordinator(repository, this, io = Dispatchers.Unconfined)
        val readiness = ConfigurationReadiness().also { it.complete(StorageStatus.READY) }
        val writer = UiConfigurationCoordinator(this, repository, readiness, UiEvents(), io = io, resets = resets)
        val resetUi = UiConfigurationCoordinator(this, repository, readiness, UiEvents(),
            io = Dispatchers.Unconfined, resets = resets)
        writer.initialize(); resetUi.initialize()
        writer.awaitIdle(); resetUi.awaitIdle()
        io.paused = true
        writer.saveConnection(repository.snapshot.connection.copy(secret = "retired-secret", rootMode = true),
            { fail("obsolete success") }, { fail("obsolete failure") })
        resetUi.reset()
        assertTrue(resets.state.pending)
        assertFalse(resets.state.working)
        assertNull(resets.access.capture())
        io.executeQueuedIo()
        yield()
        assertEquals(0, repository.writes.get())
        repository.resetSucceeds = true
        resetUi.retry()
        resetUi.awaitIdle()
        assertFalse(resets.state.pending)
        var saved = false
        writer.saveConnection(repository.snapshot.connection.copy(server = "new.invalid", secret = "new-secret"),
            { saved = true }, { fail("current write rejected") })
        io.executeQueuedIo()
        yield()
        writer.awaitIdle()
        assertTrue(saved)
        assertEquals("new-secret", repository.snapshot.connection.secret)
        assertFalse(repository.snapshot.connection.rootMode)
    }

    @Test fun lateRecoveryFailureCannotMarkTheResetStoreUnavailable() = runBlocking {
        val repository = ControllerRepository()
        val io = PausableIo()
        val resets = ConfigurationResetCoordinator(repository, this, io = Dispatchers.Unconfined)
        val readiness = ConfigurationReadiness().also { it.complete(StorageStatus.READY) }
        val recovering = UiConfigurationCoordinator(this, repository, readiness, UiEvents(), io = io, resets = resets)
        val resetUi = UiConfigurationCoordinator(this, repository, readiness, UiEvents(),
            io = Dispatchers.Unconfined, resets = resets)
        recovering.initialize(); resetUi.initialize()
        recovering.awaitIdle(); resetUi.awaitIdle()
        repository.initializeHook = { throw IOException("retired read failure") }
        io.paused = true
        recovering.retry()
        io.executeQueuedIo()
        resetUi.reset()
        yield()
        recovering.awaitIdle()
        assertEquals(StorageStatus.READY, recovering.state.value.storageStatus)
        assertNull(recovering.state.value.storageError)
        assertEquals("", recovering.state.value.connection.secret)
        assertFalse(recovering.state.value.connection.rootMode)
    }

    @Test fun lateParseResultsCannotReleaseASuccessorLeaseOrOverwriteReset() = runBlocking {
        for (failParse in listOf(false, true)) {
            val repository = ControllerRepository()
            val events = UiEvents()
            val resets = ConfigurationResetCoordinator(repository, this, io = Dispatchers.Unconfined)
            val readiness = ConfigurationReadiness().also { it.complete(StorageStatus.READY) }
            val parsing = UiConfigurationCoordinator(this, repository, readiness, events, resets = resets)
            val resetUi = UiConfigurationCoordinator(this, repository, readiness, UiEvents(),
                io = Dispatchers.Unconfined, resets = resets)
            parsing.initialize(); resetUi.initialize()
            parsing.awaitIdle(); resetUi.awaitIdle()
            val retired = CompletableDeferred<ConnectionFields>()
            parsing.parseConnection({ retired.await() }, { fail("obsolete parse applied") })
            resetUi.reset()
            val current = CompletableDeferred<ConnectionFields>()
            parsing.parseConnection({ current.await() }, {})
            if (failParse) retired.completeExceptionally(IOException("retired clipboard error"))
            else retired.complete(ConnectionFields(secret = "retired-secret", rootMode = true))
            yield()
            assertTrue("old finally must not release the new parse", parsing.state.value.writing)
            assertEquals("", parsing.state.value.connection.secret)
            assertFalse(parsing.state.value.connection.rootMode)
            events.send("end-audit-events")
            val emitted = withTimeout(5_000) {
                events.flow.takeWhile { it != UiEvent.Message("end-audit-events") }.toList()
            }
            assertEquals(listOf(UiEvent.LongMessage("配置已重置，请重新填写连接信息")), emitted)
            current.complete(ConnectionFields(server = "new.invalid", secret = "new-secret"))
            parsing.awaitIdle()
            assertEquals("new-secret", parsing.state.value.connection.secret)
        }
    }

    @Test fun timeoutWaitingForAnExecutingWriteKeepsAdmissionClosedUntilRetryClearsStorage() = runBlocking {
        val repository = ControllerRepository()
        val resets = ConfigurationResetCoordinator(repository, this, io = Dispatchers.Unconfined, stopTimeoutMillis = 20)
        val readiness = ConfigurationReadiness().also { it.complete(StorageStatus.READY) }
        val writer = UiConfigurationCoordinator(this, repository, readiness, UiEvents(), resets = resets)
        val resetUi = UiConfigurationCoordinator(this, repository, readiness, UiEvents(),
            io = Dispatchers.Unconfined, resets = resets)
        writer.initialize(); resetUi.initialize()
        writer.awaitIdle(); resetUi.awaitIdle()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        repository.saveConnectionHook = {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            Result.success(Unit)
        }
        try {
            writer.saveConnection(repository.snapshot.connection.copy(rootMode = true),
                { fail("obsolete success") }, { fail("obsolete failure") })
            withTimeout(5_000) { entered.await() }
            resetUi.reset()
            resetUi.awaitIdle()
            assertTrue(resets.state.pending)
            assertNotNull(resets.state.error)
            assertNull(resets.access.capture())
            assertEquals(0, repository.resets.get())
        } finally { release.countDown() }
        withTimeout(5_000) { resets.access.awaitPreviousOperations(resets.state.generation) }
        resetUi.retry()
        resetUi.awaitIdle()
        assertFalse(resets.state.pending)
        assertFalse(repository.snapshot.connection.rootMode)
        assertEquals("", repository.snapshot.connection.secret)
    }
}
