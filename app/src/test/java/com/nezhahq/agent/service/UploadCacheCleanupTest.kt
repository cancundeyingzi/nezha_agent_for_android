package com.nezhahq.agent.service

import com.nezhahq.agent.SilentLoggerRule
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UploadCacheCleanupTest {
    @get:Rule val directory = TemporaryFolder()
    @get:Rule val logger = SilentLoggerRule()

    @Test fun `removes only stale upload names from the real cache directory`() = runBlocking {
        val stale = File(directory.root, "nezha_upload_old.tmp").apply { writeText("partial") }
        val retained = listOf("unrelated.tmp", "nezha_upload_old.bin", "other_nezha_upload_old.tmp")
            .map { File(directory.root, it).apply { writeText("keep") } }

        cleanupStaleUploads(directory.root)

        assertFalse(stale.exists())
        retained.forEach { assertEquals("keep", it.readText()) }
        assertEquals(listOf("AgentRuntime: 已清理残留上传临时文件"), logger.messages)
    }

    @Test fun `failed deletion is reported as failure and does not prevent other cleanup`() = runBlocking {
        val undeletable = File(directory.root, "nezha_upload_nonempty.tmp").apply { mkdir() }
        File(undeletable, "retained").writeText("keep")
        val stale = File(directory.root, "nezha_upload_old.tmp").apply { writeText("partial") }

        cleanupStaleUploads(directory.root)

        assertTrue(undeletable.exists())
        assertFalse(stale.exists())
        assertEquals(1, logger.messages.count { it == "AgentRuntime: 删除残留上传临时文件失败" })
        assertEquals(1, logger.messages.count { it == "AgentRuntime: 已清理残留上传临时文件" })
    }

    @Test fun `unreadable directory does not report a successful cleanup`() = runBlocking {
        cleanupStaleUploads(File(directory.root, "missing"))

        assertEquals(listOf("AgentRuntime: 枚举残留上传临时文件失败"), logger.messages)
    }

    @Test fun `cancellation before cleanup leaves actual cache files untouched`() = runBlocking {
        val stale = File(directory.root, "nezha_upload_old.tmp").apply { writeText("partial") }
        val cleaning = launch(start = CoroutineStart.UNDISPATCHED) {
            cancel()
            cleanupStaleUploads(directory.root)
        }
        cleaning.join()

        assertTrue(cleaning.isCancelled)
        assertEquals("partial", stale.readText())
        assertTrue(logger.messages.isEmpty())
    }
}
