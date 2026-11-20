package com.nezhahq.agent.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AgentServiceLifecycleTest {
    @Test fun cancellingAUiWaitDoesNotCancelCleanupOrReleaseTheStartFence() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val lifecycle = AgentServiceLifecycle(scope)
            val session = lifecycle.onCreated()
            val stop = lifecycle.requestStop {}
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) { stop.await() }
            waiter.cancelAndJoin()
            assertFalse(lifecycle.start { true })
            assertNull(stop.outcome.value)
            lifecycle.onDestroyed(session) {}
            withTimeout(5_000) { stop.await() }
            val late = lifecycle.onCreated()
            assertFalse(lifecycle.acceptsCommand(late, null))
            assertEquals(AgentStopPhase.STOPPED, lifecycle.state.value.phase)
        } finally { scope.cancel() }
    }

    @Test fun stopDoesNotWaitForAnUndeliveredStartAndRejectsItsLateCommand() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val lifecycle = AgentServiceLifecycle(scope)
            var oldCommand = 0L
            assertTrue(lifecycle.start { oldCommand = it; true })
            withTimeout(5_000) { lifecycle.requestStop {}.await() }
            assertEquals(AgentStopPhase.STOPPED, lifecycle.state.value.phase)

            var newCommand = 0L
            assertTrue(lifecycle.start { newCommand = it; true })
            val session = lifecycle.onCreated()
            assertFalse(lifecycle.acceptsCommand(session, oldCommand))
            assertFalse(lifecycle.acceptsCommand(session, null))
            assertTrue(lifecycle.acceptsCommand(session, newCommand))
            assertTrue(lifecycle.acceptsCommand(session, null))

            val stop = lifecycle.requestStop {}
            assertFalse(lifecycle.start { true })
            assertFalse(lifecycle.acceptsCommand(session, newCommand))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            lifecycle.onDestroyed(session) { entered.complete(Unit); release.await() }
            withTimeout(5_000) { entered.await() }
            assertNull(stop.outcome.value)
            assertEquals(AgentStopPhase.STOPPING, lifecycle.state.value.phase)
            release.complete(Unit)
            withTimeout(5_000) { stop.await() }
            assertEquals(AgentStopPhase.STOPPED, lifecycle.state.value.phase)
            assertTrue(lifecycle.start { true })
        } finally { scope.cancel() }
    }

    @Test fun duplicateStopsShareTheRequestAndAnOldDestroyCannotStopTheSuccessor() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val lifecycle = AgentServiceLifecycle(scope)
            val first = lifecycle.onCreated()
            var requests = 0
            val stop = lifecycle.requestStop { requests++ }
            assertSame(stop, lifecycle.requestStop { requests++ })
            assertEquals(1, requests)
            lifecycle.onDestroyed(first) {}
            withTimeout(5_000) { stop.await() }
            assertTrue(lifecycle.start { true })
            val successor = lifecycle.onCreated()
            lifecycle.onDestroyed(first) { fail("old cleanup ran twice") }
            val nextStop = lifecycle.requestStop { requests++ }
            assertNull(nextStop.outcome.value)
            lifecycle.onDestroyed(successor) {}
            withTimeout(5_000) { nextStop.await() }
        } finally { scope.cancel() }
    }

    @Test fun cleanupFailureRetainsOwnershipAndRetryCompletesOnlyAfterActualExit() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val retry = CompletableDeferred<Unit>()
            val lifecycle = AgentServiceLifecycle(scope, retryDelay = { retry.await() })
            val session = lifecycle.onCreated()
            val stop = lifecycle.requestStop {}
            var attempts = 0
            lifecycle.onDestroyed(session) { if (++attempts == 1) error("native process alive") }
            assertNotNull(withTimeout(5_000) { runCatching { stop.await() }.exceptionOrNull() })
            assertEquals(AgentStopPhase.PENDING, lifecycle.state.value.phase)
            assertFalse(lifecycle.start { true })
            assertSame(stop, lifecycle.requestStop {})
            assertNull(stop.outcome.value)
            retry.complete(Unit)
            withTimeout(5_000) { stop.await() }
            assertEquals(2, attempts)
        } finally { scope.cancel() }
    }

    @Test fun timeoutAndPlatformFailureKeepTheFenceUntilTheServiceActuallyExits() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val lifecycle = AgentServiceLifecycle(scope, stopTimeoutMillis = 20)
            val session = lifecycle.onCreated()
            val timedOut = lifecycle.requestStop {}
            assertNotNull(withTimeout(5_000) { runCatching { timedOut.await() }.exceptionOrNull() })
            assertFalse(lifecycle.start { true })
            val retried = lifecycle.requestStop { error("stopService rejected") }
            assertSame(timedOut, retried)
            assertNotNull(runCatching { retried.await() }.exceptionOrNull())
            assertFalse(lifecycle.acceptsCommand(session, null))
            lifecycle.onDestroyed(session) {}
            withTimeout(5_000) { lifecycle.state.first { it.phase == AgentStopPhase.STOPPED } }
            assertTrue(lifecycle.start { true })
        } finally { scope.cancel() }
    }

    @Test fun resetFenceRemainsAfterSuccessfulStopAndRejectsFailedPlatformStarts() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val lifecycle = AgentServiceLifecycle(scope)
            assertFalse(lifecycle.start { false })
            assertNotNull(runCatching { lifecycle.start { error("Android IPC failed") } }.exceptionOrNull())
            lifecycle.blockForReset(true)
            withTimeout(5_000) { lifecycle.requestStop {}.await() }
            assertFalse(lifecycle.start { true })
            val late = lifecycle.onCreated()
            assertFalse(lifecycle.acceptsCommand(late, null))
            lifecycle.blockForReset(false)
            assertFalse(lifecycle.acceptsCommand(late, null))
            assertTrue(lifecycle.start { true })
        } finally { scope.cancel() }
    }
}
