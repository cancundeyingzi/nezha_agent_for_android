package com.nezhahq.agent.service

import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability
import com.nezhahq.agent.ui.main.ControllerRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LiveRemoteCapabilitiesTest {
    @Test fun directoryAndCapabilityChangesPublishCompleteDurableSnapshots() {
        val repository = ControllerRepository()
        val live = LiveRemoteCapabilities(repository)
        val notifications = mutableListOf<RemoteCapabilities>()
        val observer = live.observeRevocations {
            assertEquals(repository.loadRemoteCapabilities(), it)
            notifications += it
        }
        try {
            live.saveRemoteCapability(RemoteCapability.FILE_MANAGER, true).getOrThrow()
            live.saveRemoteCapability(RemoteCapability.MCP_WRITE, true).getOrThrow()
            live.saveMcpWorkDirectory("/storage/emulated/0/Download/work").getOrThrow()
            assertTrue(notifications.last().isEnabled(RemoteCapability.MCP_WRITE))
            live.saveMcpWorkDirectory("").getOrThrow()
            assertFalse(notifications.last().isEnabled(RemoteCapability.MCP_WRITE))
            live.resetStorage()
            assertEquals(RemoteCapabilities(), notifications.last())
            assertEquals(5, notifications.size)
        } finally {
            observer.close()
        }
    }

    @Test fun localRevocationAndFinalCommitOwnTheSameBoundary() {
        val live = LiveRemoteCapabilities(ControllerRepository())
        val fallback = RemoteCapabilities(configQueryEnabled = true)
        val executor = Executors.newFixedThreadPool(2)
        val claimed = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val revokeStarted = CountDownLatch(1)
        val events = java.util.concurrent.ConcurrentLinkedQueue<String>()
        try {
            val committing = executor.submit {
                live.claim(fallback, { check(it.configQueryEnabled) }) {
                    claimed.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                    events.add("commit")
                }
            }
            assertTrue(claimed.await(5, TimeUnit.SECONDS))
            val revoking = executor.submit {
                revokeStarted.countDown()
                live.saveRemoteCapability(RemoteCapability.CONFIG_QUERY, false).getOrThrow()
                events.add("revoke")
            }
            assertTrue(revokeStarted.await(5, TimeUnit.SECONDS))
            finish.countDown()
            committing.get(5, TimeUnit.SECONDS)
            revoking.get(5, TimeUnit.SECONDS)
            val denied = runCatching {
                live.claim(fallback, { check(it.configQueryEnabled) }) { events.add("late commit") }
            }
            assertTrue(denied.isFailure)
            assertEquals(listOf("commit", "revoke"), events.toList())
        } finally {
            finish.countDown()
            executor.shutdownNow()
        }
    }
}
