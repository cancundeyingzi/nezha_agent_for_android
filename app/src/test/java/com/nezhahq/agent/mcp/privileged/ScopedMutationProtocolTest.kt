package com.nezhahq.agent.mcp.privileged

import com.nezhahq.agent.BuildConfig
import com.nezhahq.agent.mcp.helper.HelperIsolation
import com.nezhahq.agent.mcp.helper.HelperSession
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Gate
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Open
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Operation
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Stage
import com.nezhahq.agent.mcp.transport.HelperDeadline
import com.nezhahq.agent.mcp.transport.HelperProtocol
import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.transport.ProtocolFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceReceipt
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

class ScopedMutationProtocolTest {
    private val binding = ScopedReadProtocol.Binding("/storage/emulated/0/工作区", "目录/file", 15, 42, 81)
    private val stage = Stage(".nezha-mcp-stage-25b7b18d-321d-4c87-b711-c368fe8c28b7")
    private val sha = "a".repeat(64)
    private val write = Open(binding, Operation.WRITE, 37, 416, sha, stage = stage)
    private val delete = Open(binding, Operation.DELETE, recursive = true, targetDevice = 15, targetInode = 444, targetUid = 10234)

    @Test fun onlyOperationSpecificFieldsAndPinnedWorkspaceDescendantsCanCrossThePipe() {
        val dedicated = binding.copy(root = "/data/user/0/${BuildConfig.APPLICATION_ID}/files/mcp-workspace")
        for (open in listOf(write, write.copy(operation = Operation.UPLOAD, ifMatch = null, size = 0), delete,
                            write.copy(binding = dedicated, newOwnerUid = 10234))) {
            val bytes = ScopedMutationProtocol.encode(open)
            assertEquals(open, ScopedMutationProtocol.decode(bytes))
            assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.decode(bytes + 1.toByte()) }
            assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.decode(bytes.copyOf(bytes.size - 1)) }
        }
        val invalid = listOf(
            write.copy(binding = binding.copy(root = "/data/local/tmp/work")),
            write.copy(binding = binding.copy(root = "/data/user/0/not.this.app/files/mcp-workspace")),
            write.copy(binding = binding.copy(root = "/data/user/0/${BuildConfig.APPLICATION_ID}/files/preferences")),
            write.copy(binding = binding.copy(root = "/storage/emulated/0")),
            write.copy(binding = binding.copy(root = "/storage/emulated/0/AnDrOiD/work")),
            write.copy(binding = binding.copy(relative = "../secret")),
            write.copy(binding = binding.copy(relative = stage.name)),
            write.copy(stage = null), write.copy(recursive = true), write.copy(mode = 512),
            write.copy(stage = stage.copy(name = "../" + stage.name)), write.copy(size = 524_289),
            write.copy(ifMatch = "A".repeat(64)), delete.copy(size = 1), delete.copy(stage = stage),
            delete.copy(targetUid = -1), write.copy(targetDevice = 15, targetInode = 0, targetUid = 1000),
            write.copy(binding = dedicated), write.copy(newOwnerUid = 1000), delete.copy(newOwnerUid = 1000)
        )
        for (open in invalid) assertTrue(runCatching { ScopedMutationProtocol.encode(open) }.isFailure)
        val malformed = ScopedMutationProtocol.encode(delete)
        malformed[malformed.lastIndex] = 2
        assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.decode(malformed) }
    }

    @Test fun mutationModeRequiresPrivilegedIdentityAndRejectsOrdinaryRequestAndReadFrames() {
        val nonce = ByteArray(32) { 7 }
        for (uid in listOf(0, 2000, 10123)) {
            val isolation = object : HelperIsolation {
                override fun establish(nonce: ByteArray) = HelperProtocol.Hello(2, nonce, uid, uid, 10, 10, 150)
                override fun terminate() = Unit
            }
            val session = HelperSession(isolation, emptyMap())
            for (kind in listOf(Kind.READ_OPEN, Kind.REQUEST, Kind.MUT_ALLOW, Kind.MUT_OPEN, Kind.MUT_RECOVER)) {
                val input = ByteArrayOutputStream().also { HelperProtocol.Writer(it).frame(kind, ByteArray(kind.minimum)) }
                val output = ByteArrayOutputStream()
                val result = runCatching { session.run(ByteArrayInputStream(input.toByteArray()), output, nonce,
                    1000, scopedMutation = true) }
                if (uid == 10123) {
                    assertTrue(result.isSuccess)
                    assertEquals(0, output.size())
                } else {
                    assertTrue(result.exceptionOrNull() is ProtocolFailure)
                    val stream = ByteArrayInputStream(output.toByteArray())
                    val reader = HelperProtocol.Reader(stream)
                    val hello = HelperProtocol.decodeHello(reader.payload(reader.header(setOf(Kind.HELLO))))
                    assertTrue(hello.verified(nonce, uid, HelperProtocol.SCOPED_MUTATION_VERSION))
                    assertEquals(-1, stream.read())
                }
            }
        }
    }

    @Test fun onePermitCanAuthorizeOnlyOneStepAndExpiredPermitCannotRun() {
        val grant = ByteArrayOutputStream().also { HelperProtocol.Writer(it).frame(Kind.MUT_ALLOW, ByteArray(0)) }
        val requests = ByteArrayOutputStream()
        val session = ScopedMutationSession(HelperProtocol.Reader(ByteArrayInputStream(grant.toByteArray())),
            HelperProtocol.Writer(requests), HelperDeadline.afterMillis(5000))
        var count = 0
        session.gate(Gate.REMOVE) { count++ }
        assertThrows(IOException::class.java) { session.gate(Gate.COMPLETE) { count++ } }
        assertEquals(1, count)
        val stream = ByteArrayInputStream(requests.toByteArray())
        val reader = HelperProtocol.Reader(stream)
        assertEquals(Gate.REMOVE, ScopedMutationProtocol.gate(reader.payload(reader.header(setOf(Kind.MUT_GATE)))))
        assertEquals(0, reader.payload(reader.header(setOf(Kind.MUT_APPLIED))).size)
        assertEquals(Gate.COMPLETE, ScopedMutationProtocol.gate(reader.payload(reader.header(setOf(Kind.MUT_GATE)))))
        assertEquals(-1, stream.read())

        var time = 0L
        val permit = object : ByteArrayInputStream(grant.toByteArray()) {
            override fun read(): Int { time = 2_000_000; return super.read() }
        }
        val expired = ScopedMutationSession(HelperProtocol.Reader(permit), HelperProtocol.Writer(ByteArrayOutputStream()),
            HelperDeadline.afterMillis(1) { time })
        val failure = assertThrows(WorkspaceFailure::class.java) { expired.gate(Gate.REMOVE) { count++ } }
        assertEquals("timeout", failure.message)
        assertEquals(1, count)
    }

    @Test fun terminalFieldsRejectBadDigestsCountsOrStatus() {
        val receipt = WorkspaceReceipt(37, sha)
        assertEquals(receipt, ScopedMutationProtocol.receipt(ScopedMutationProtocol.encodeReceipt(receipt)))
        val bytes = ScopedMutationProtocol.encodeFailure(WorkspaceFailure("commit_unconfirmed", 4))
        val failure = ScopedMutationProtocol.failure(bytes)
        assertEquals("commit_unconfirmed", failure.message)
        assertEquals(4, failure.deletedCount)
        assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.failure(bytes.also { it[0] = -1 }) }
        assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.deleted(ByteBuffer.allocate(4).putInt(1001).array()) }
        assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.finish(ByteArray(64)) }
        assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.receipt(ByteArray(4)) }
        assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.stageCreated(ByteArray(20)) }
    }

    @Test fun recoveryRequiresKnownStageIdentityAndAnOwnedHiddenName() {
        val record = ScopedMutationProtocol.Recovery(binding, stage.name, binding.device, 123, binding.device,
            450, 2000, 10003)
        val bytes = ScopedMutationProtocol.encodeRecovery(record)
        assertEquals(record, ScopedMutationProtocol.decodeRecovery(bytes))
        for (bad in listOf(record.copy(stageName = "untouched"), record.copy(stageName = "../" + stage.name),
                           record.copy(stageInode = 0), record.copy(stageUid = 10003),
                           record.copy(parentDevice = binding.device + 1))) {
            assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.encodeRecovery(bad) }
        }
        assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.decodeRecovery(bytes + 1.toByte()) }
    }

    @Test fun abstractSocketOfferBindsPeerAndRequiresSeparateChallenges() {
        val endpoint = ByteArray(32) { 1 }
        val client = ByteArray(32) { 2 }
        val server = ByteArray(32) { 3 }
        val pin = ScopedMutationProtocol.Pin(binding, endpoint, client, server, 141, 10023)
        val bytes = ScopedMutationProtocol.encodePin(pin)
        val decoded = ScopedMutationProtocol.decodePin(bytes)
        assertEquals(binding, decoded.binding)
        assertEquals(141, decoded.parentPid)
        assertEquals(10023, decoded.parentUid)
        assertArrayEquals(client, decoded.clientProof)
        assertArrayEquals(server, decoded.serverProof)
        assertEquals("nz-ws-" + "01".repeat(32), decoded.socketName)
        for (bad in listOf(
            ScopedMutationProtocol.Pin(binding, endpoint, client, client, 141, 10023),
            ScopedMutationProtocol.Pin(binding, endpoint, client, server, 1, 10023),
            ScopedMutationProtocol.Pin(binding, endpoint, client, server, 141, 2000),
            ScopedMutationProtocol.Pin(binding, endpoint, client, server, 141, 110023))) {
            assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.encodePin(bad) }
        }
        assertThrows(ProtocolFailure::class.java) { ScopedMutationProtocol.decodePin(bytes + 0.toByte()) }
    }
}
