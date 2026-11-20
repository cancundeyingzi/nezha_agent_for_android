package com.nezhahq.agent.ui.main

import com.nezhahq.agent.SilentLoggerRule
import com.nezhahq.agent.core.config.StorageStatus
import com.nezhahq.agent.service.AgentServiceLifecycle
import com.nezhahq.agent.simulator.SimulatorSessionStore
import com.nezhahq.agent.ui.UiEvents
import com.nezhahq.agent.util.ConfigurationReadiness
import com.nezhahq.agent.util.ConfigurationResetCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ConfigurationResetCoordinatorTest {
    @get:Rule val silentLogger = SilentLoggerRule()

    @Test fun resetWaitsForBothOwnersAndKeepsTheirAdmissionClosedThroughTheStorageWrite() = runBlocking {
        val repository = ControllerRepository()
        val lifecycle = AgentServiceLifecycle()
        val sessions = SimulatorSessionStore()
        val agent = CompletableDeferred<Unit>()
        val simulator = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val reset = ConfigurationResetCoordinator(repository, this,
            blockStarts = { lifecycle.blockForReset(it); sessions.blockForReset(it) },
            stopAndAwait = {
                entered.complete(Unit)
                coroutineScope { awaitAll(async { agent.await() }, async { simulator.await() }) }
            })
        reset.request()
        entered.await()
        assertFalse(lifecycle.start { true })
        assertNull(sessions.reserve())
        assertEquals(0, repository.resets.get())
        agent.complete(Unit)
        assertEquals(0, repository.resets.get())
        simulator.complete(Unit)
        awaitReset(reset) { !it.pending }
        assertEquals(1, repository.resets.get())
        assertTrue(lifecycle.start { true })
        assertNotNull(sessions.reserve())
    }

    @Test fun failedOrTimedOutStopCannotBeBypassedByOrdinaryUiRetry() = runBlocking {
        val repository = ControllerRepository()
        var canStop = false
        var stopAttempts = 0
        val reset = ConfigurationResetCoordinator(repository, this, stopAndAwait = {
            stopAttempts++
            check(canStop)
        })
        val configuration = UiConfigurationCoordinator(this, repository,
            ConfigurationReadiness().also { it.complete(StorageStatus.READY) }, UiEvents(), resets = reset)
        configuration.initialize()
        configuration.awaitIdle()
        configuration.reset()
        assertTrue(configuration.state.value.resetPending)
        assertFalse(configuration.state.value.canPersist)
        assertEquals(0, repository.resets.get())
        configuration.retry()
        assertEquals(2, stopAttempts)
        assertEquals(0, repository.resets.get())
        canStop = true
        configuration.retry()
        configuration.awaitIdle()
        assertEquals(3, stopAttempts)
        assertEquals(1, repository.resets.get())
        assertFalse(configuration.state.value.resetPending)
    }

    @Test fun timeoutPreservesPendingResetAndDoesNotClearTheConfiguration() = runBlocking {
        val repository = ControllerRepository()
        val release = CompletableDeferred<Unit>()
        var blocked = false
        val reset = ConfigurationResetCoordinator(repository, this, blockStarts = { blocked = it },
            stopAndAwait = { release.await() }, stopTimeoutMillis = 20)
        reset.request()
        awaitReset(reset) { !it.working }
        assertTrue(reset.state.pending)
        assertTrue(blocked)
        assertEquals(0, repository.resets.get())
        release.complete(Unit)
        reset.retry()
        awaitReset(reset) { !it.pending }
        assertFalse(blocked)
    }

    @Test fun replacingTheUiCannotLoseTheResetOrApplyOldSecretsWhileItIsPending() = runBlocking {
        val repository = ControllerRepository()
        val release = CompletableDeferred<Unit>()
        val reset = ConfigurationResetCoordinator(repository, this, stopAndAwait = { release.await() })
        val firstOwner = CoroutineScope(SupervisorJob() + coroutineContext.minusKey(kotlinx.coroutines.Job))
        val readiness = ConfigurationReadiness().also { it.complete(StorageStatus.READY) }
        val first = UiConfigurationCoordinator(firstOwner, repository, readiness, UiEvents(), resets = reset)
        first.initialize()
        first.awaitIdle()
        first.reset()
        first.close()
        firstOwner.cancel()
        val replacement = UiConfigurationCoordinator(this, repository, readiness, UiEvents(), resets = reset)
        replacement.initialize()
        assertTrue(replacement.state.value.resetPending)
        assertEquals("", replacement.state.value.connection.secret)
        assertFalse(replacement.state.value.connection.rootMode)
        assertEquals(0, repository.resets.get())
        release.complete(Unit)
        replacement.awaitIdle()
        assertFalse(replacement.state.value.resetPending)
        assertEquals("", replacement.state.value.connection.secret)
        // A later screen reads the latest repository, rather than replaying a stale reset snapshot.
        repository.snapshot = repository.snapshot.copy(connection = repository.snapshot.connection.copy(secret = "new-secret"))
        val later = UiConfigurationCoordinator(this, repository, readiness, UiEvents(), resets = reset)
        later.initialize()
        later.awaitIdle()
        assertEquals("new-secret", later.state.value.connection.secret)
    }

    private suspend fun awaitReset(reset: ConfigurationResetCoordinator,
        predicate: (com.nezhahq.agent.util.ConfigurationResetState) -> Boolean) {
        withTimeout(5_000) {
            val done = CompletableDeferred<Unit>()
            val observation = reset.observe { if (predicate(it)) done.complete(Unit) }
            try { done.await() } finally { observation.close() }
        }
    }
}
