package com.nezhahq.agent.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.protobuf.ByteString
import com.nezhahq.agent.mcp.transfer.TransferSession
import com.nezhahq.agent.mcp.transfer.TransferTimeouts
import com.nezhahq.agent.mcp.workspace.R2WorkspaceAccess
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import proto.Nezha.IOStreamData

@RunWith(AndroidJUnit4::class)
class WorkspaceTransferRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()

    @Test fun uploadedMagicBytesAreDownloadedThroughTheWorkspaceBackend() = withWorkspace { root ->
        assumeTrue("kernel does not expose a usable mount identity", workspaceMountIdentityAvailable(root))
        val target = File(root, "payload")
        val body = ByteString.copyFromUtf8("NZTE")
        val uploaded = exchange(root, target, "upload", 4) { peer, _ ->
            assertEquals("NZTU", peer.next().substring(0, 4).toStringUtf8())
            peer.incoming.send(body)
            peer.next()
        }
        assertEquals("NZTO", uploaded.substring(0, 4).toStringUtf8())
        assertArrayEquals(body.toByteArray(), target.readBytes())
        val downloaded = exchange(root, target, "download", 0) { peer, _ ->
            assertEquals("NZTD", peer.next().substring(0, 4).toStringUtf8())
            val chunk = peer.next()
            assertEquals("NZTC", chunk.substring(0, 4).toStringUtf8())
            assertEquals(body, chunk.substring(12))
            peer.next()
        }
        assertEquals(uploaded, downloaded)
    }

    @Test fun revokingAnUploadAndHeartbeatsWithoutProgressBothCleanUncommittedFiles() = withWorkspace { root ->
        assumeTrue("kernel does not expose a usable mount identity", workspaceMountIdentityAvailable(root))
        val target = File(root, "partial")
        for (revoked in listOf(true, false)) {
            val terminal = exchange(root, target, "upload", 4, idle = if (revoked) 5_000 else 900) { peer, session ->
                assertEquals("NZTU", peer.next().substring(0, 4).toStringUtf8())
                peer.incoming.send(ByteString.copyFromUtf8("x"))
                if (revoked) session.revoke { false }
                val keepAlive = launch {
                    while (true) {
                        delay(50)
                        peer.incoming.send(ByteString.EMPTY)
                    }
                }
                try { peer.next() } finally { keepAlive.cancel() }
            }
            assertEquals(if (revoked) "NZTEpermission_denied" else "NZTEtimeout", terminal.toStringUtf8())
            assertFalse(target.exists())
            assertTrue(root.list()!!.isEmpty())
        }
    }

    @Test fun missingMountIdentityRejectsBothTransfersBeforeAnyBodyOrTemporaryFile() = withWorkspace { root ->
        assumeFalse("kernel exposes a usable mount identity", workspaceMountIdentityAvailable(root))
        val read = File(root, "existing").apply { writeText("original") }
        val write = File(root, "new")
        for ((op, target) in listOf("download" to read, "upload" to write)) {
            val response = exchange(root, target, op, 1) { peer, _ -> peer.next() }
            assertEquals("NZTEcapability_unavailable", response.toStringUtf8())
        }
        assertEquals("original", read.readText())
        assertEquals(listOf("existing"), root.list()!!.toList())
    }

    private fun withWorkspace(block: suspend CoroutineScope.(File) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "transfer-test-" + UUID.randomUUID())
        assertTrue(root.mkdir())
        try { withTimeout(30_000) { block(root) } } finally { root.deleteRecursively() }
    }

    private suspend fun CoroutineScope.exchange(
        root: File, target: File, op: String, size: Int, idle: Long = 5_000,
        block: suspend CoroutineScope.(Peer, TransferSession) -> ByteString
    ): ByteString {
        val peer = Peer()
        val access = R2WorkspaceAccess(WorkspaceFiles(root, root), {}, { it() })
        val session = TransferSession(this, peer::rpc, { access }, TransferTimeouts(15_000, idle, 250, 1_000))
        try {
            session.handle("""{"stream_id":"test","op":"$op","path":"${target.absolutePath}","size":$size}""")
            assertArrayEquals(byteArrayOf(-1, 5, -1, 5) + "test".toByteArray(), peer.next().toByteArray())
            val terminal = block(peer, session)
            assertTrue(peer.outgoing.receiveCatching().isClosed)
            return terminal
        } finally {
            session.close()
        }
    }

    private class Peer {
        val incoming = Channel<ByteString>(Channel.RENDEZVOUS)
        val outgoing = Channel<ByteString>(Channel.RENDEZVOUS)

        fun rpc(requests: Flow<IOStreamData>): Flow<IOStreamData> = channelFlow {
            launch {
                try { requests.collect { outgoing.send(it.data) } }
                finally { incoming.close(); outgoing.close() }
            }
            for (data in incoming) send(IOStreamData.newBuilder().setData(data).build())
        }.buffer(0)

        suspend fun next(): ByteString {
            while (true) {
                val data = outgoing.receive()
                if (data.size() > 0) return data
            }
        }
    }
}
