package com.nezhahq.agent.mcp.privileged

import com.google.protobuf.ByteString
import com.nezhahq.agent.mcp.transfer.TransferRequest
import com.nezhahq.agent.mcp.transfer.sendDownload
import com.nezhahq.agent.mcp.transfer.TransferFrames
import com.nezhahq.agent.mcp.transport.*
import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import com.nezhahq.agent.mcp.workspace.relativeComponents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import java.nio.ByteBuffer

/** Authenticated read-only helper stream. The application retains its local directory pin until cleanup. */
internal class PrivilegedWorkspaceDownload(
    private val launcher: HelperLauncher,
    private val owner: HelperLifecycleOwner?
) {
    suspend fun transfer(request: TransferRequest, files: WorkspaceFiles, send: suspend (ByteString, () -> Unit) -> Unit,
                         check: () -> Unit, progress: () -> Unit, retainFinal: (() -> Unit, AutoCloseable) -> Unit): ByteString {
        if (request.upload || launcher.backend == HelperBackend.APPLICATION) throw WorkspaceFailure("capability_unavailable")
        check()
        return files.pinDownloadRoot(check).use { pin ->
            val relative = relativeComponents(request.path, pin.path).joinToString("/")
            val binding = ScopedReadProtocol.Binding(pin.path, relative, pin.device, pin.inode, pin.mountId)
            exchange(binding, send, check, progress, retainFinal)
        }
    }

    internal suspend fun exchange(binding: ScopedReadProtocol.Binding, send: suspend (ByteString, () -> Unit) -> Unit,
                                  check: () -> Unit, progress: () -> Unit, retainFinal: (() -> Unit, AutoCloseable) -> Unit): ByteString = supervisorScope {
        val payload = ScopedReadProtocol.encode(binding)
        val nonce = HelperProtocol.nonce()
        check()
        val spec = HelperLaunchSpec(nonce, HelperProtocol.MAX_LIFETIME_MILLIS, scopedDownload = true)
        val lease = try { launcher.launch(spec) } catch (_: HelperFailure) { throw WorkspaceFailure("capability_unavailable") }
        lease.use {
            // A shared launcher may select another backend for a concurrent request. This
            // lease owns the captured service permit, expected UID and HELLO verification.
            val validIdentity = when (lease.backend) {
                HelperBackend.ROOT -> lease.expectedUid == 0
                HelperBackend.SHIZUKU -> lease.expectedUid == 0 || lease.expectedUid == 2000
                HelperBackend.APPLICATION -> false
            }
            if (!validIdentity) throw WorkspaceFailure("capability_unavailable")
            val authorized = {
                check()
                try { lease.requireReadGrant() } catch (_: HelperFailure) { throw WorkspaceFailure("permission_denied") }
            }
            val body = async(start = CoroutineStart.LAZY) {
                HelperIoPools.diagnostic.discard(owner) {
                    val buffer = ByteArray(1024)
                    var remaining = 64 * 1024
                    while (remaining > 0) {
                        val count = lease.stderr.read(buffer, 0, minOf(buffer.size, remaining))
                        if (count <= 0) break
                        remaining -= count
                    }
                }
                val reader = HelperProtocol.Reader(lease.stdout)
                val writer = HelperProtocol.Writer(lease.stdin)
                val size = HelperIoPools.protocol.run(owner) {
                    val hello = HelperProtocol.decodeHello(reader.payload(reader.header(setOf(Kind.HELLO))))
                    if (!hello.verified(nonce, lease.expectedUid, HelperProtocol.SCOPED_READ_VERSION) ||
                        hello.startTimeTicks <= 0) throw WorkspaceFailure("capability_unavailable")
                    lease.acceptIdentity(hello)
                    lease.beforeRequest()
                    authorized()
                    writer.frame(Kind.READ_OPEN, payload)
                    val header = reader.header(setOf(Kind.READ_SIZE, Kind.READ_ERROR))
                    val bytes = reader.payload(header)
                    if (header.kind == Kind.READ_ERROR) throw WorkspaceFailure(ScopedReadProtocol.error(bytes.single()))
                    ByteBuffer.wrap(bytes).long
                }
                val hash = sendDownload(size, { buffer ->
                    authorized()
                    HelperIoPools.protocol.run(owner) {
                        val header = reader.header(setOf(Kind.READ_DATA, Kind.READ_END, Kind.READ_ERROR))
                        val bytes = reader.payload(header)
                        when (header.kind) {
                            Kind.READ_END -> -1
                            Kind.READ_DATA -> { bytes.copyInto(buffer); bytes.size }
                            else -> throw WorkspaceFailure(ScopedReadProtocol.error(bytes.single()))
                        }
                    }
                }, { frame -> authorized(); send(frame, authorized) }, progress)
                authorized()
                val terminalGrant = lease.retainReadGrant()
                retainFinal({
                    try { terminalGrant.requireLive() } catch (_: HelperFailure) { throw WorkspaceFailure("permission_denied") }
                }, terminalGrant)
                TransferFrames.success(size, hash)
            }
            try {
                lease.observeReadRevocation { body.cancel(ReadRevoked()) }.use { body.await() }
            } catch (_: ReadRevoked) {
                throw WorkspaceFailure("permission_denied")
            } catch (_: HelperFailure) {
                throw WorkspaceFailure("capability_unavailable")
            } finally {
                body.cancel()
            }
        }
    }

    private class ReadRevoked : CancellationException("permission_denied")
}
