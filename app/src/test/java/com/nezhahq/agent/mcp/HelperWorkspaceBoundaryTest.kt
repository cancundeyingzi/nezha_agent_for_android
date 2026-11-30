package com.nezhahq.agent.mcp

import com.nezhahq.agent.core.mcp.McpErrorCode
import com.nezhahq.agent.core.mcp.McpTaskFamily
import com.nezhahq.agent.core.task.TaskTypes
import com.nezhahq.agent.mcp.helper.HelperIsolation
import com.nezhahq.agent.mcp.helper.HelperRequestHandler
import com.nezhahq.agent.mcp.helper.HelperSession
import com.nezhahq.agent.mcp.transport.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class HelperWorkspaceBoundaryTest {
    private val tasks = listOf(TaskTypes.FS_WRITE, TaskTypes.FS_DELETE, TaskTypes.FS_TRANSFER)

    @Test fun parentRejectsWorkspaceOperationsBeforeStartingAnySelectedHelper() = runBlocking {
        for (backend in HelperBackend.entries) {
            val launcher = object : HelperLauncher {
                override val backend = backend
                override suspend fun launch(spec: HelperLaunchSpec): HelperProcessLease = throw AssertionError("unexpected helper launch")
            }
            for (type in tasks) {
                val result = McpHelperTransport().exchange(launcher, HelperCall(1, type, "{}"),
                    HelperDeadline.afterMillis(1000)) { throw AssertionError("unexpected reservation") }
                assertEquals(McpErrorCode.CAPABILITY_UNAVAILABLE, (result as HelperExchangeResult.Failed).error?.code)
            }
        }
    }

    @Test fun verifiedChildRejectsEvenAnAccidentallyInstalledMutationHandlerBeforeParsing() {
        val nonce = ByteArray(HelperProtocol.NONCE_BYTES) { it.toByte() }
        for (uid in listOf(0, 2000, 10213)) for (type in tasks) {
            var terminated = false
            val isolation = object : HelperIsolation {
                override fun establish(nonce: ByteArray) =
                    HelperProtocol.Hello(HelperProtocol.VERSION, nonce, uid, uid, 123, 123, 456)
                override fun terminate() { terminated = true }
            }
            val data = ByteArrayOutputStream().also {
                HelperProtocol.Writer(it).frame(HelperProtocol.Kind.REQUEST, HelperProtocol.encodeRequest(
                    HelperProtocol.Request(1, type, 1000, 0, "sentinel invalid JSON")
                ))
            }
            val output = ByteArrayOutputStream()
            val handlers = McpTaskFamily.entries.associateWith { HelperRequestHandler { _, _, _ -> error("unexpected execution") } }
            HelperSession(isolation, handlers).run(ByteArrayInputStream(data.toByteArray()), output, nonce, 1000)
            val source = ByteArrayInputStream(output.toByteArray())
            val reader = HelperProtocol.Reader(source)
            val hello = HelperProtocol.decodeHello(reader.payload(reader.header(setOf(HelperProtocol.Kind.HELLO))))
            assertTrue(hello.verified(nonce, uid))
            assertEquals(0, reader.payload(reader.header(setOf(HelperProtocol.Kind.UNAVAILABLE))).size)
            assertEquals(-1, source.read())
            assertTrue(terminated)
        }
    }
}
