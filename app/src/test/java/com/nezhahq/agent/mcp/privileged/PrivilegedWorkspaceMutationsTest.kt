package com.nezhahq.agent.mcp.privileged

import com.google.protobuf.ByteString
import com.nezhahq.agent.core.mcp.McpBusinessError
import com.nezhahq.agent.core.mcp.McpErrorCode
import com.nezhahq.agent.mcp.privileged.PrivilegedWorkspaceMutations.Claims
import com.nezhahq.agent.mcp.privileged.PrivilegedWorkspaceMutations.Prepared
import com.nezhahq.agent.mcp.privileged.PrivilegedWorkspaceMutations.UploadBody
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Gate
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Open
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Operation
import com.nezhahq.agent.mcp.transport.*
import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceReceipt
import com.nezhahq.agent.mcp.workspace.hex
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

class PrivilegedWorkspaceMutationsTest {
    private val binding = ScopedReadProtocol.Binding("/storage/emulated/0/share", "sub/file", 8, 31, 29)
    private val stage = ScopedMutationProtocol.Stage(".nezha-mcp-stage-00000000-0000-4000-8000-000000000010")
    private val empty = ByteArray(0)
    private val claim: (() -> Unit) -> Unit = { it() }
    private fun delete(recursive: Boolean) =
        Prepared(Open(binding, Operation.DELETE, recursive = recursive, targetDevice = 8, targetInode = 33, targetUid = 2000))

    private fun HelperProtocol.Writer.created(uid: Int = 0) =
        frame(Kind.MUT_STAGE, ByteBuffer.allocate(20).putLong(8).putLong(32).putInt(uid).array())

    @Test fun directoryDescriptorRequiresBothKernelPeerCredentialsAndTheFreshPipeProof() {
        val hello = HelperProtocol.Hello(4, HelperProtocol.nonce(), 2000, 2000, 123, 123, 456)
        val proof = HelperProtocol.nonce()
        for ((pid, uid) in listOf(122 to 2000, 123 to 0)) {
            val error = runCatching { WorkspaceRootSender.authenticatePeer(hello, pid, uid, proof) {
                error("Unexpected peer must not be asked for a proof")
            } }.exceptionOrNull()
            assertEquals("capability_unavailable", error?.message)
        }
        val stale = proof.clone().apply { this[0] = this[0].inc() }
        assertThrows(WorkspaceFailure::class.java) {
            WorkspaceRootSender.authenticatePeer(hello, 123, 2000, proof) { stale }
        }
        WorkspaceRootSender.authenticatePeer(hello, 123, 2000, proof) { proof.copyOf() }
    }

    @Test fun writeAndTransferSplitDataAtHelperFrameLimitAndVerifyTheSameReceipt() = runBlocking {
        val content = ByteArray(170_003) { it.toByte() }
        val hash = MessageDigest.getInstance("SHA-256").apply { update(content) }.hex()
        for (operation in listOf(Operation.WRITE, Operation.UPLOAD)) {
            val backend = if (operation == Operation.WRITE) HelperBackend.ROOT else HelperBackend.SHIZUKU
            val expected = WorkspaceReceipt(content.size.toLong(), hash)
            val uid = if (backend == HelperBackend.ROOT) 0 else 2000
            val launcher = Launcher(backend) {
                created(uid)
                frame(Kind.MUT_READY, empty)
                gate(Gate.COMPLETE)
                frame(Kind.MUT_APPLIED, empty)
                frame(Kind.MUT_DONE, ScopedMutationProtocol.encodeReceipt(expected))
            }
            val open = Open(binding, operation, content.size.toLong(), stage = stage)
            var permits = 0
            var ready = false
            var registered = false
            var reads = 0
            val prepared = Prepared(open) { created ->
                assertEquals(ScopedMutationProtocol.CreatedStage(8, 32, uid), created)
                registered = true
            }
            val result = launcher.exchange(operation, {}, { _, _, _ -> prepared },
                Claims({ action -> permits++; action() }),
                UploadBody({ assertTrue(registered); ready = true }, {
                    assertTrue(ready)
                    assertEquals(0, reads++)
                    ByteString.copyFrom(content)
                }, {}, null))
            assertEquals(expected, result.written)
            assertEquals(1, permits)
            assertTrue(launcher.closed)
            assertTrue(launcher.terminalVerified)
            val raw = ByteArrayInputStream(launcher.sent.toByteArray())
            val reader = HelperProtocol.Reader(raw)
            fun read(kind: Kind) = reader.payload(reader.header(setOf(kind)))
            assertEquals(binding, ScopedMutationProtocol.decodePin(read(Kind.MUT_PIN)).binding)
            assertEquals(open, ScopedMutationProtocol.decode(read(Kind.MUT_OPEN)))
            read(Kind.MUT_STAGE_OK)
            val transmitted = ByteArrayOutputStream()
            repeat(3) { transmitted.write(read(Kind.MUT_DATA)) }
            assertArrayEquals(content, transmitted.toByteArray())
            assertEquals(hash, read(Kind.MUT_FINISH).toString(Charsets.US_ASCII))
            read(Kind.MUT_ALLOW)
            assertEquals(0, raw.available())
        }
    }

    @Test fun wrongNonceRealUidEffectiveUidVersionOrSessionNeverPreparesAStage() = runBlocking {
        val mutations: List<(HelperProtocol.Hello) -> HelperProtocol.Hello> = listOf(
            { it.copy(nonce = ByteArray(32)) }, { it.copy(uid = 2000) }, { it.copy(effectiveUid = 2000) },
            { it.copy(version = 3) }, { it.copy(startTimeTicks = 0) }, { it.copy(sessionId = 9) }
        )
        for (change in mutations) {
            val launcher = Launcher().apply { identity = change }
            val error = runCatching {
                launcher.exchange(Operation.DELETE, {},
                    { _, _, _ -> error("unauthenticated prepare") }, Claims(claim, claim))
            }.exceptionOrNull()
            assertEquals("capability_unavailable", error?.message)
            assertEquals(0, launcher.sent.size())
            assertTrue(launcher.closed)
            launcher.diagnostic.awaitRead()
        }
    }

    @Test fun aRevokedOriginalBinderBlocksCommitAfterSuccessfulOpen() = runBlocking {
        val launcher = Launcher(HelperBackend.SHIZUKU) { gate(Gate.COMPLETE) }
        launcher.denyAtCheck = 6 // HELLO, pin, descriptor handoff, pin ACK, OPEN, destructive permission.
        var approved = false
        val error = runCatching {
            launcher.exchange(Operation.DELETE, {},
                { _, _, _ -> delete(false) }, Claims({ action -> approved = true; action() }, claim))
        }.exceptionOrNull()
        assertEquals("permission_denied", error?.message)
        assertFalse(approved)
        assertEquals(listOf(Kind.MUT_PIN, Kind.MUT_OPEN), launcher.frames())
        assertTrue(launcher.closed)
    }

    @Test fun stageOwnershipAndDurableRegistrationBothPrecedeTheFirstDataByte() = runBlocking {
        for (wrongUid in listOf(false, true)) {
            val launcher = Launcher { created(if (wrongUid) 2000 else 0); frame(Kind.MUT_READY, empty) }
            val open = Open(binding, Operation.UPLOAD, 1, stage = stage)
            var entered = false
            val error = runCatching {
                launcher.exchange(Operation.UPLOAD, {}, { _, _, _ ->
                    Prepared(open) { entered = true; throw WorkspaceFailure("staging_unavailable") }
                }, Claims(claim), UploadBody({ fail("Premature READY") }, { error("Unexpected upload data") }, {}, null))
            }.exceptionOrNull()
            assertEquals(if (wrongUid) "io_error" else "staging_unavailable", error?.message)
            assertEquals(!wrongUid, entered)
            assertEquals(listOf(Kind.MUT_PIN, Kind.MUT_OPEN), launcher.frames())
        }
    }

    @Test fun rootProofAndJournalRecoveryUseTheOriginalSessionBeforeOpeningTheUpload() = runBlocking {
        val record = ScopedMutationProtocol.Recovery(binding, stage.name, 8, 21, 8, 22, 0, -1)
        val launcher = Launcher {
            frame(Kind.MUT_RECOVER_FAILED, ScopedMutationProtocol.encodeFailure(WorkspaceFailure("conflict")))
            frame(Kind.MUT_RECOVERED, empty)
            frame(Kind.MUT_ERROR, ScopedMutationProtocol.encodeFailure(WorkspaceFailure("not_found")))
        }
        val error = runCatching {
            launcher.exchange(Operation.WRITE, {}, { _, _, setup ->
                assertEquals("conflict", runCatching { setup.recover(record) }.exceptionOrNull()?.message)
                setup.recover(record.copy(stageInode = 23))
                Prepared(Open(binding, Operation.WRITE, stage = stage))
            }, Claims(claim), UploadBody({ fail("Unexpected READY") }, { null }, {}, null))
        }.exceptionOrNull()
        assertEquals("not_found", error?.message)
        assertEquals(listOf(Kind.MUT_PIN, Kind.MUT_RECOVER, Kind.MUT_RECOVER, Kind.MUT_OPEN), launcher.frames())
    }

    @Test fun failedRootProofStopsBeforeParentDirectoryCreationAndOpen() = runBlocking {
        val launcher = Launcher {
            frame(Kind.MUT_ERROR, ScopedMutationProtocol.encodeFailure(WorkspaceFailure("capability_unavailable")))
        }
        launcher.acceptPin = false
        var mayCreateDirectories = false
        val error = runCatching {
            launcher.exchange(Operation.UPLOAD, {}, { _, _, setup ->
                mayCreateDirectories = true
                Prepared(Open(binding, Operation.UPLOAD, stage = stage))
            }, Claims(claim), UploadBody({}, { null }, {}, null))
        }.exceptionOrNull()
        assertEquals("capability_unavailable", error?.message)
        assertFalse(mayCreateDirectories)
        assertEquals(listOf(Kind.MUT_PIN), launcher.frames())
    }

    @Test fun recursiveDeletionCountsConfirmedUnlinksAndKeepsOneUnacknowledgedPermitUnknown() = runBlocking {
        val launcher = Launcher {
            gate(Gate.REMOVE)
            frame(Kind.MUT_APPLIED, empty)
            gate(Gate.COMPLETE)
        }
        val confirmations = mutableListOf<Boolean>()
        var uncertain = 0
        val error = runCatching {
            launcher.exchange(Operation.DELETE, {},
                { _, _, _ -> delete(true) }, Claims(claim, claim, { confirmations += it }, { uncertain++ }))
        }.exceptionOrNull() as WorkspaceFailure
        assertEquals("commit_unconfirmed", error.message)
        assertEquals(1, error.deletedCount)
        assertEquals(listOf(false), confirmations)
        assertEquals(1, uncertain)
        assertEquals(listOf(Kind.MUT_PIN, Kind.MUT_OPEN, Kind.MUT_ALLOW, Kind.MUT_ALLOW), launcher.frames())
    }

    @Test fun explicitRefusalKeepsThePriorCountAndReleasesOnlyTheLastClaim() = runBlocking {
        val launcher = Launcher {
            gate(Gate.REMOVE)
            frame(Kind.MUT_APPLIED, empty)
            gate(Gate.COMPLETE)
            frame(Kind.MUT_ERROR, ScopedMutationProtocol.encodeFailure(WorkspaceFailure("conflict", 1)))
        }
        var rejected = 0
        val error = runCatching {
            launcher.exchange(Operation.DELETE, {},
                { _, _, _ -> delete(true) }, Claims(claim, claim, {}, { error("not ambiguous") }, { rejected++ }))
        }.exceptionOrNull() as WorkspaceFailure
        assertEquals("conflict", error.message)
        assertEquals(1, error.deletedCount)
        assertEquals(1, rejected)
        assertTrue(launcher.terminalVerified)
    }

    @Test fun aMissingOrContradictoryFinalReceiptAfterAckPreservesTheActualCount() = runBlocking {
        for (tail in listOf(false, true)) {
            val launcher = Launcher {
                gate(Gate.COMPLETE)
                frame(Kind.MUT_APPLIED, empty)
                if (tail) frame(Kind.MUT_DONE, ByteBuffer.allocate(4).putInt(2).array())
            }
            val error = runCatching {
                launcher.exchange(Operation.DELETE, {},
                    { _, _, _ -> delete(false) }, Claims(claim, claim))
            }.exceptionOrNull() as WorkspaceFailure
            assertEquals("commit_unconfirmed", error.message)
            assertEquals(1, error.deletedCount)
            assertFalse(launcher.terminalVerified)
        }
    }

    @Test fun recursiveRequestCannotBeInventedByAHelper() = runBlocking {
        val launcher = Launcher { gate(Gate.REMOVE) }
        val error = runCatching {
            launcher.exchange(Operation.DELETE, {},
                { _, _, _ -> delete(false) }, Claims(claim, claim))
        }.exceptionOrNull() as WorkspaceFailure
        assertEquals("io_error", error.message)
        assertEquals(0, error.deletedCount)
        assertEquals(listOf(Kind.MUT_PIN, Kind.MUT_OPEN), launcher.frames())
    }

    @Test fun replacingParentRootDuringClaimStopsBeforeAllowIsSent() = runBlocking {
        val launcher = Launcher { gate(Gate.COMPLETE) }
        var current = true
        launcher.verifyLocation = { if (!current) throw WorkspaceFailure("conflict") }
        var rejected = 0
        val denied = runCatching {
            launcher.exchange(Operation.DELETE, {}, { _, _, _ -> delete(false) }, Claims(
                { action -> action(); current = false }, claim, {}, { error("No permission was sent") }, { rejected++ }))
        }.exceptionOrNull() as WorkspaceFailure
        assertEquals("conflict", denied.message)
        assertEquals(0, denied.deletedCount)
        assertEquals(1, rejected)
        assertEquals(listOf(Kind.MUT_PIN, Kind.MUT_OPEN), launcher.frames())
    }

    @Test fun revocationWhileWaitingForUploadBodyClosesTheLeaseWithoutGrantingCommit() = runBlocking {
        val launcher = Launcher { created(); frame(Kind.MUT_READY, empty) }
        val open = Open(binding, Operation.UPLOAD, 3, stage = stage)
        val error = runCatching {
            launcher.exchange(Operation.UPLOAD, {}, { _, _, _ -> Prepared(open) {} },
                Claims(claim), UploadBody({}, {
                    checkNotNull(launcher.revoke).invoke()
                    kotlinx.coroutines.awaitCancellation()
                }, {}, null))
        }.exceptionOrNull() as WorkspaceFailure
        assertEquals("permission_denied", error.message)
        assertTrue(launcher.closed)
        assertEquals(listOf(Kind.MUT_PIN, Kind.MUT_OPEN, Kind.MUT_STAGE_OK), launcher.frames())
    }

    private fun HelperProtocol.Writer.gate(value: Gate) = frame(Kind.MUT_GATE, byteArrayOf(value.tag.toByte()))

    private suspend fun Launcher.exchange(operation: Operation, check: () -> Unit,
            prepare: (HelperProcessLease, () -> Unit, PrivilegedWorkspaceMutations.PreparationChannel) -> Prepared,
            claims: Claims, upload: UploadBody? = null) =
        PrivilegedWorkspaceMutations(this, null).exchange(operation, check, { lease, authorize, setup ->
            setup.pin(binding, verifyLocation) { hello, offer, _, live ->
                assertEquals(123, hello.pid)
                assertEquals(lease.expectedUid, hello.uid)
                offer(ScopedMutationProtocol.Pin(binding, HelperProtocol.nonce(), HelperProtocol.nonce(),
                    HelperProtocol.nonce(), 111, 10001))
                live()
            }
            prepare(lease, authorize, setup)
        }, claims, upload)

    private class Launcher(override val backend: HelperBackend = HelperBackend.ROOT,
                           val reply: HelperProtocol.Writer.() -> Unit = {}) : HelperLauncher {
        val sent = ByteArrayOutputStream()
        val diagnostic = TestHelperStderr()
        var identity: (HelperProtocol.Hello) -> HelperProtocol.Hello = { it }
        var acceptPin = true
        var verifyLocation: () -> Unit = {}
        var denyAtCheck = Int.MAX_VALUE
        var closed = false
        var terminalVerified = false
        @Volatile var revoke: (() -> Unit)? = null

        fun frames(): List<Kind> {
            val input = ByteArrayInputStream(sent.toByteArray())
            val reader = HelperProtocol.Reader(input)
            return buildList {
                while (input.available() > 0) {
                    val header = reader.header(Kind.entries.toSet())
                    reader.payload(header)
                    add(header.kind)
                }
            }
        }

        override suspend fun launch(spec: HelperLaunchSpec): HelperProcessLease {
            assertTrue(spec.scopedMutation)
            assertFalse(spec.scopedDownload)
            val uid = if (backend == HelperBackend.ROOT) 0 else 2000
            val bytes = ByteArrayOutputStream()
            HelperProtocol.Writer(bytes).apply {
                val hello = identity(HelperProtocol.Hello(4, spec.nonce, uid, uid, 123, 123, 456))
                frame(Kind.HELLO, HelperProtocol.encodeHello(hello))
                if (acceptPin) frame(Kind.MUT_PIN_OK, ByteArray(0))
                reply()
            }
            return object : HelperProcessLease {
                override val backend = this@Launcher.backend
                override val expectedUid = uid
                override val stdout = ByteArrayInputStream(bytes.toByteArray())
                override val stderr = diagnostic
                override val stdin = sent
                private var checks = 0
                override fun beforeRequest() {
                    if (++checks >= denyAtCheck) throw HelperFailure(McpBusinessError(
                        McpErrorCode.PERMISSION_DENIED, "permission_denied"))
                }
                override fun requireReadGrant() = Unit
                override fun finishMutationProtocol() { terminalVerified = true }
                override fun acceptIdentity(hello: HelperProtocol.Hello) = Unit
                override fun observeReadRevocation(listener: () -> Unit): AutoCloseable {
                    revoke = listener
                    return AutoCloseable { revoke = null }
                }
                override fun close() { closed = true }
            }
        }
    }
}
