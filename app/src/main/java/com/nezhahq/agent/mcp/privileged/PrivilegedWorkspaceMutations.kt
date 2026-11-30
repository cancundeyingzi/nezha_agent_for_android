package com.nezhahq.agent.mcp.privileged

import com.google.protobuf.ByteString
import com.nezhahq.agent.core.mcp.McpErrorCode
import com.nezhahq.agent.core.mcp.McpLimits
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Gate
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Open
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Operation
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Recovery
import com.nezhahq.agent.mcp.transfer.TransferFailure
import com.nezhahq.agent.mcp.transfer.receiveUpload
import com.nezhahq.agent.mcp.transport.*
import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.workspace.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.MessageDigest

internal typealias SendWorkspaceRoot = (HelperProtocol.Hello, (ScopedMutationProtocol.Pin) -> Unit, () -> Unit, () -> Unit) -> Unit

/** The app authenticates a single helper and owns the journal and leases until that process exits. */
internal class PrivilegedWorkspaceMutations(private val launcher: HelperLauncher, private val owner: HelperLifecycleOwner?) {
    suspend fun upload(files: WorkspaceFiles, path: String, size: Long, mode: Int?, createDirs: Boolean,
                       ifMatch: String?, expected: String?, transfer: Boolean, ready: suspend () -> Unit,
                       receive: suspend () -> ByteString?, progress: () -> Unit, check: () -> Unit,
                       claim: (() -> Unit) -> Unit): WorkspaceReceipt {
        val operation = if (transfer) Operation.UPLOAD else Operation.WRITE
        val result = exchange(operation, check, { lease, authorize, setup ->
            val pin = files.preparePrivilegedUpload(path, size, createDirs, authorize, { root ->
                setup.pinRoot(root, path)
            }) { root, record ->
                if (root.path != record.root) throw WorkspaceFailure("permission_denied")
                setup.recover(Recovery(root.binding(record.target), record.name, record.parentDev, record.parentIno,
                    record.stageDev, record.stageIno, record.stageUid, record.replacementUid))
            }
            pin.bind(lease, path) { binding ->
                Open(binding, operation, size, mode, ifMatch,
                    stage = ScopedMutationProtocol.Stage(checkNotNull(pin.stageName)),
                    targetDevice = pin.targetDevice, targetInode = pin.targetInode, targetUid = pin.targetUid,
                    newOwnerUid = pin.newOwnerUid)
            }
        }, Claims(claim), UploadBody(ready, receive, progress, expected))
        return checkNotNull(result.written)
    }

    suspend fun delete(files: WorkspaceFiles, path: String, recursive: Boolean, check: () -> Unit,
                       authorizeRemove: (() -> Unit) -> Unit, authorizeComplete: (() -> Unit) -> Unit,
                       confirmed: (Boolean) -> Unit, uncertain: () -> Unit, rejected: () -> Unit): Int =
        exchange(Operation.DELETE, check, { lease, authorize, setup ->
            val pin = files.preparePrivilegedDelete(path, authorize) { root -> setup.pinRoot(root, path) }
            pin.bind(lease, path) { binding ->
                Open(binding, Operation.DELETE, recursive = recursive, targetDevice = pin.targetDevice,
                    targetInode = pin.targetInode, targetUid = pin.targetUid)
            }
        }, Claims(authorizeComplete, authorizeRemove, confirmed, uncertain, rejected)).deleted

    private fun WorkspaceMutationPin.bind(lease: HelperProcessLease, path: String,
                                           open: (ScopedReadProtocol.Binding) -> Open): Prepared {
        try {
            val request = open(root.binding(path))
            val prepared = Prepared(request) { stage -> confirmStage(stage.device, stage.inode, stage.uid) }
            lease.retainMutationPin(this)
            return prepared
        } catch (failure: Throwable) {
            try { close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun WorkspaceRootPin.binding(target: String) = ScopedReadProtocol.Binding(
        path, relativeComponents(target, path).joinToString("/"), device, inode, mountId
    )

    private fun PreparationChannel.pinRoot(root: WorkspaceRootPin, path: String) {
        val binding = root.binding(path)
        pin(binding, root::verifyLocation) { helper, announce, authorize, live ->
            WorkspaceRootSender.send(root, binding, helper, announce, authorize, live)
        }
    }

    internal data class UploadBody(val ready: suspend () -> Unit, val receive: suspend () -> ByteString?,
                                  val progress: () -> Unit, val expected: String?)
    internal data class Outcome(val written: WorkspaceReceipt? = null, val deleted: Int = 0)
    internal class Prepared(val open: Open, val register: (ScopedMutationProtocol.CreatedStage) -> Unit = {
        throw ProtocolFailure()
    })
    internal interface PreparationChannel {
        fun pin(binding: ScopedReadProtocol.Binding, verifyLocation: () -> Unit, transfer: SendWorkspaceRoot)
        fun recover(record: Recovery)
    }

    /** Only the authenticated APPLIED message counts an unlink. An ALLOW can reach the child even
     * when a pipe write fails locally. Keep this distinction through cancellation of native IO. */
    internal class Claims(
        val complete: (() -> Unit) -> Unit,
        val remove: ((() -> Unit) -> Unit)? = null,
        private val confirmed: (Boolean) -> Unit = {},
        private val uncertain: () -> Unit = {},
        private val rejected: () -> Unit = {}
    ) {
        private var pending: Gate? = null
        private var completed = false
        private var awaitingSync = false
        private var stopped = false
        var deleted = 0
            private set

        @Synchronized fun begin(gate: Gate) {
            if (stopped || completed || pending != null) throw ProtocolFailure()
            pending = gate
        }

        @Synchronized fun nextGate() {
            if (stopped || completed || pending != null) throw ProtocolFailure()
            // The helper cannot request the next unlink until the preceding parent fsync succeeds.
            awaitingSync = false
        }

        @Synchronized fun applied() {
            if (stopped) throw ProtocolFailure()
            val gate = pending ?: throw ProtocolFailure()
            pending = null
            completed = gate == Gate.COMPLETE
            awaitingSync = true
            if (remove != null) {
                deleted++
                confirmed(completed)
            }
        }

        @Synchronized fun notSent() {
            if (!stopped && pending != null) {
                pending = null
                rejected()
            }
        }

        @Synchronized fun helperError(bytes: ByteArray): WorkspaceFailure {
            if (stopped) throw ProtocolFailure()
            val failure = ScopedMutationProtocol.failure(bytes)
            if (failure.deletedCount != deleted || completed && failure.message != "commit_unconfirmed") {
                throw ProtocolFailure()
            }
            if (pending != null && failure.message != "commit_unconfirmed") {
                pending = null
                rejected()
            }
            awaitingSync = failure.message == "commit_unconfirmed"
            return failure
        }

        @Synchronized fun stop(code: String): WorkspaceFailure {
            val unknown = pending != null || awaitingSync
            if (!stopped && unknown) uncertain()
            stopped = true
            return WorkspaceFailure(if (unknown) "commit_unconfirmed" else code, deleted)
        }
    }

    internal suspend fun exchange(operation: Operation, check: () -> Unit,
                                  prepare: (HelperProcessLease, () -> Unit, PreparationChannel) -> Prepared, claims: Claims,
                                  upload: UploadBody? = null): Outcome {
        val budget = if (operation == Operation.UPLOAD) HelperProtocol.MAX_LIFETIME_MILLIS
                     else (McpLimits.DEFAULT_FILE_TIMEOUT_SECONDS * 1000).toInt()
        val spec = HelperLaunchSpec(HelperProtocol.nonce(), budget, scopedMutation = true)
        check()
        if (launcher.backend == HelperBackend.APPLICATION) throw WorkspaceFailure("capability_unavailable")
        try {
            return withTimeoutOrNull(budget.toLong()) {
                launcher.launch(spec).use { lease ->
                    val validUid = when (lease.backend) {
                        HelperBackend.ROOT -> lease.expectedUid == 0
                        HelperBackend.SHIZUKU -> lease.expectedUid == 0 || lease.expectedUid == 2000
                        HelperBackend.APPLICATION -> false
                    }
                    if (!validUid) throw WorkspaceFailure("capability_unavailable")
                    supervisorScope {
                        val task = async(start = CoroutineStart.LAZY) {
                            val context = currentCoroutineContext()
                            val authorize = { context.ensureActive(); lease.fast(); check() }
                            val wire = Wire(lease, claims, operation, authorize)
                            val prepared = HelperIoPools.protocol.run(owner) {
                                wire.authenticate(spec)
                                authorize()
                                val request = prepare(lease, authorize, wire)
                                wire.open(request.open)
                                request
                            }
                            if (operation == Operation.DELETE) {
                                wire.remove(prepared.open.recursive)
                            } else {
                                wire.upload(prepared, checkNotNull(upload))
                            }
                        }
                        try {
                            lease.observeReadRevocation { task.cancel(GrantRevoked()) }.use { task.await() }
                        } finally {
                            task.cancel()
                        }
                    }
                }
            } ?: throw claims.stop("timeout")
        } catch (_: GrantRevoked) {
            throw claims.stop("permission_denied")
        } catch (failure: CancellationException) {
            claims.stop("permission_denied")
            throw failure
        } catch (failure: WorkspaceFailure) {
            throw claims.stop(failure.message ?: "io_error")
        } catch (failure: HelperFailure) {
            throw claims.stop(if (failure.error.code == McpErrorCode.BUSY) "busy" else "capability_unavailable")
        } catch (failure: TransferFailure) {
            throw claims.stop(failure.category)
        } catch (_: SecurityException) {
            throw claims.stop("permission_denied")
        } catch (_: Exception) {
            throw claims.stop("io_error")
        }
    }

    private inner class Wire(val lease: HelperProcessLease, val claims: Claims, val operation: Operation,
                             val authorize: () -> Unit) : PreparationChannel {
        private val reader = HelperProtocol.Reader(lease.stdout)
        private val writer = HelperProtocol.Writer(lease.stdin)
        private var recoveries = 0
        private lateinit var identity: HelperProtocol.Hello
        private var pinned: ScopedReadProtocol.Binding? = null
        private var verifyLocation: (() -> Unit)? = null

        fun authenticate(spec: HelperLaunchSpec) {
            HelperIoPools.diagnostic.discard(owner) {
                val buffer = ByteArray(1024)
                var remaining = 64 * 1024
                while (remaining > 0) {
                    val n = lease.stderr.read(buffer, 0, minOf(buffer.size, remaining))
                    if (n <= 0) break
                    remaining -= n
                }
            }
            val hello = try {
                HelperProtocol.decodeHello(reader.payload(reader.header(setOf(Kind.HELLO))))
            } catch (_: IOException) { throw WorkspaceFailure("capability_unavailable") }
            if (!hello.verified(spec.nonce, lease.expectedUid, HelperProtocol.SCOPED_MUTATION_VERSION) ||
                hello.startTimeTicks <= 0) throw WorkspaceFailure("capability_unavailable")
            lease.acceptIdentity(hello)
            lease.live()
            identity = hello
        }

        private fun send(kind: Kind, bytes: ByteArray) = writer.frame(kind, bytes)

        fun open(open: Open) {
            if (open.operation != operation || pinned != open.binding) throw ProtocolFailure()
            val payload = ScopedMutationProtocol.encode(open)
            lease.live()
            authorize()
            checkNotNull(verifyLocation).invoke()
            send(Kind.MUT_OPEN, payload)
        }

        override fun pin(binding: ScopedReadProtocol.Binding, verifyLocation: () -> Unit, transfer: SendWorkspaceRoot) {
            if (pinned != null) throw ProtocolFailure()
            lease.live()
            authorize()
            verifyLocation()
            var announced = false
            transfer(identity, { offer ->
                if (announced || offer.binding != binding) throw ProtocolFailure()
                announced = true
                send(Kind.MUT_PIN, ScopedMutationProtocol.encodePin(offer))
            }, authorize, { lease.live(); authorize() })
            if (!announced) throw ProtocolFailure()
            read(Kind.MUT_PIN_OK)
            lease.live()
            authorize()
            verifyLocation()
            this.verifyLocation = verifyLocation
            pinned = binding
        }

        override fun recover(record: Recovery) {
            if (operation == Operation.DELETE || ++recoveries > 4) throw ProtocolFailure()
            val root = pinned ?: throw ProtocolFailure()
            if (record.binding.copy(relative = root.relative) != root) throw ProtocolFailure()
            val request = ScopedMutationProtocol.encodeRecovery(record)
            lease.live()
            authorize()
            checkNotNull(verifyLocation).invoke()
            send(Kind.MUT_RECOVER, request)
            val header = reader.header(setOf(Kind.MUT_RECOVERED, Kind.MUT_RECOVER_FAILED))
            val reply = reader.payload(header)
            if (header.kind == Kind.MUT_RECOVER_FAILED) {
                val failure = ScopedMutationProtocol.failure(reply)
                if (failure.deletedCount != 0) throw ProtocolFailure()
                throw failure
            }
        }

        private fun read(kind: Kind): ByteArray {
            val header = reader.header(setOf(kind, Kind.MUT_ERROR))
            val payload = reader.payload(header)
            if (header.kind == Kind.MUT_ERROR) {
                val failure = claims.helperError(payload)
                lease.finishMutationProtocol()
                throw failure
            }
            return payload
        }

        /** The live Binder RPC and both pipe directions run outside application grant/session locks. */
        private fun grant(recursive: Boolean): Gate {
            val gate = ScopedMutationProtocol.gate(read(Kind.MUT_GATE))
            val claim = when (gate) {
                Gate.COMPLETE -> claims.complete
                Gate.REMOVE -> {
                    if (!recursive || claims.deleted >= 999) throw ProtocolFailure()
                    claims.remove ?: throw ProtocolFailure()
                }
            }
            claims.nextGate()
            lease.live()
            authorize()
            checkNotNull(verifyLocation).invoke()
            var issued = false
            claim {
                authorize()
                claims.begin(gate)
                issued = true
            }
            if (!issued) throw WorkspaceFailure("permission_denied")
            try { checkNotNull(verifyLocation).invoke() } catch (failure: Exception) {
                claims.notSent()
                throw failure
            }
            send(Kind.MUT_ALLOW, empty)
            read(Kind.MUT_APPLIED)
            claims.applied()
            return gate
        }

        suspend fun remove(recursive: Boolean): Outcome = HelperIoPools.protocol.run(owner) {
            while (grant(recursive) != Gate.COMPLETE) { /* Each child needs its own grant. */ }
            val total = ScopedMutationProtocol.deleted(read(Kind.MUT_DONE))
            if (total != claims.deleted) throw ProtocolFailure()
            lease.finishMutationProtocol()
            Outcome(deleted = total)
        }

        suspend fun upload(prepared: Prepared, body: UploadBody): Outcome {
            val size = prepared.open.size
            HelperIoPools.protocol.run(owner) {
                val stage = ScopedMutationProtocol.stageCreated(read(Kind.MUT_STAGE))
                if (stage.uid != lease.expectedUid || stage.device != prepared.open.binding.device) throw ProtocolFailure()
                lease.live()
                authorize()
                prepared.register(stage)
                authorize()
                send(Kind.MUT_STAGE_OK, empty)
                read(Kind.MUT_READY)
                authorize()
            }
            body.ready()
            val digest = MessageDigest.getInstance("SHA-256")
            receiveUpload(size, body.receive, { bytes ->
                HelperIoPools.protocol.run(owner) {
                    var start = 0
                    while (start < bytes.size) {
                        authorize()
                        val end = minOf(bytes.size, start + Kind.MUT_DATA.maximum)
                        send(Kind.MUT_DATA, if (start == 0 && end == bytes.size) bytes else bytes.copyOfRange(start, end))
                        start = end
                    }
                    digest.update(bytes)
                }
            }, body.progress)
            return HelperIoPools.protocol.run(owner) {
                val hash = digest.hex()
                if (body.expected != null && body.expected != hash) throw WorkspaceFailure("conflict")
                authorize()
                send(Kind.MUT_FINISH, hash.toByteArray(Charsets.US_ASCII))
                grant(false)
                val receipt = ScopedMutationProtocol.receipt(read(Kind.MUT_DONE))
                if (receipt.size != size || receipt.sha256 != hash) throw ProtocolFailure()
                lease.finishMutationProtocol()
                Outcome(written = receipt)
            }
        }
    }

    private companion object {
        private val empty = ByteArray(0)
        private class GrantRevoked : CancellationException("permission_denied")

        private fun HelperProcessLease.live() {
            try { beforeRequest() } catch (_: HelperFailure) { throw WorkspaceFailure("permission_denied") }
        }

        private fun HelperProcessLease.fast() {
            try { requireReadGrant() } catch (_: HelperFailure) { throw WorkspaceFailure("permission_denied") }
        }
    }
}
