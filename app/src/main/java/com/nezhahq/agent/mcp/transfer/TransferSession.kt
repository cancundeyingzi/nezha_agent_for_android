package com.nezhahq.agent.mcp.transfer

import com.google.protobuf.ByteString
import com.nezhahq.agent.mcp.workspace.R2WorkspaceAccess
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import com.nezhahq.agent.mcp.privileged.PrivilegedWorkspaceMutations
import com.nezhahq.agent.util.Logger
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import proto.Nezha.IOStreamData

internal data class TransferTimeouts(
    val totalMs: Long = 300_000,
    val idleMs: Long = 30_000,
    val heartbeatMs: Long = 30_000,
    val finishMs: Long = 5_000
)

internal typealias ScopedTransferDownload = suspend (
    request: TransferRequest, files: WorkspaceFiles, send: suspend (ByteString, () -> Unit) -> Unit,
    check: () -> Unit, progress: () -> Unit, retainFinal: (() -> Unit, AutoCloseable) -> Unit
) -> ByteString

/** All children, including the one rejection stream, belong to one RequestTask registration. */
internal class TransferSession(
    scope: CoroutineScope,
    private val rpc: (Flow<IOStreamData>) -> Flow<IOStreamData>,
    private val bind: (upload: Boolean) -> R2WorkspaceAccess?,
    private val timeouts: TransferTimeouts = TransferTimeouts(),
    private val privilegedDownload: ScopedTransferDownload? = null,
    private val privilegedMutations: PrivilegedWorkspaceMutations? = null
) : AutoCloseable {
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val workers = CoroutineScope(scope.coroutineContext + owner + Dispatchers.IO)
    private val entries = mutableMapOf<String, Entry>()

    fun handle(data: String) {
        val intake = parseTransfer(data) ?: return
        val request = intake.request
        var bindError = "permission_denied"
        val access = try {
            request?.let { bind(it.upload) }
        } catch (e: WorkspaceFailure) {
            bindError = e.message ?: "io_error"
            null
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            bindError = "io_error"
            null
        }
        val worker = synchronized(entries) {
            if (!owner.isActive || entries.containsKey(intake.id)) return
            val error = when {
                request == null -> "invalid_argument"
                access == null -> bindError
                entries.values.count { !it.rejection } >= 2 -> "busy"
                else -> null
            }
            if (error != null && entries.values.any { it.rejection }) return
            val entry = Entry(request?.upload == true, error != null)
            val deadline = ProgressDeadline(timeouts)
            entries[intake.id] = entry
            workers.launch(start = CoroutineStart.LAZY) {
                try {
                    exchange(intake, access, entry, error, deadline)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Logger.e("MCP 文件传输流断开，未确认终帧")
                }
            }.also { job ->
                job.invokeOnCompletion { synchronized(entries) { entries.remove(intake.id) } }
            }
        }
        worker.start()
    }

    fun revoke(canContinue: (upload: Boolean) -> Boolean) {
        val entriesToStop = synchronized(entries) { entries.values.filter { !it.rejection && !canContinue(it.upload) } }
        entriesToStop.forEach { it.stop(TransferRevoked()) }
    }

    override fun close() = owner.cancel()

    private suspend fun exchange(
        intake: TransferIntake, access: R2WorkspaceAccess?, entry: Entry, error: String?, deadline: ProgressDeadline
    ) = coroutineScope {
        val wire = Wire()
        val peer = async {
            try {
                var remaining = intake.request?.size ?: 0L
                rpc(wire.requests()).collect { message ->
                    val count = message.data.size()
                    if (count > 0 && entry.upload && !entry.rejection) {
                        if (count > remaining || count > TransferFrames.MAX_FRAME) {
                            entry.stop(TransferOverrun())
                        } else {
                            remaining -= count
                            wire.accept(message.data)
                        }
                    }
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The transfer body observes a closed peer and never attempts a new RPC.
                false
            } finally {
                entry.stop(PeerClosed())
                wire.disconnect()
            }
        }
        try {
            val attachMs = if (error == null) timeouts.idleMs else timeouts.finishMs
            if (withTimeoutOrNull(minOf(attachMs, deadline.remainingMillis())) { wire.send(TransferFrames.hello(intake.id)) } == null) {
                Logger.e("MCP 文件传输握手超时")
                return@coroutineScope
            }
            val terminal = if (error != null) TransferFrames.error(error) else {
                val request = checkNotNull(intake.request)
                val bound = checkNotNull(access)
                perform(request, bound, entry, wire, deadline)
            }
            wire.finishBody()
            val completed = withTimeoutOrNull(timeouts.finishMs) {
                if (intake.request?.upload == false && terminal.startsWith(ByteString.copyFromUtf8("NZTO"))) {
                    val bound = checkNotNull(access)
                    val guard = {
                        if (!owner.isActive) throw PeerClosed()
                        entry.checkFinalGrant(required = privilegedDownload != null)
                        // A real Shizuku permission probe may suspend delivery while local grants change.
                        bound.check()
                        if (!owner.isActive) throw PeerClosed()
                    }
                    try {
                        wire.send(terminal, guard)
                    } catch (_: TransferRevoked) {
                        wire.send(TransferFrames.error("permission_denied"))
                    } catch (failure: WorkspaceFailure) {
                        wire.send(TransferFrames.error(failure.message ?: "permission_denied"))
                    } catch (_: SecurityException) {
                        wire.send(TransferFrames.error("permission_denied"))
                    }
                } else wire.send(terminal)
                wire.halfClose()
                peer.await()
            } == true
            if (!completed) Logger.e("MCP 文件传输收尾未获对端确认")
        } finally {
            wire.finishBody()
            wire.disconnect()
            peer.cancel()
            entry.releaseFinalGrant()
        }
        Unit
    }

    private suspend fun perform(
        request: TransferRequest, access: R2WorkspaceAccess, entry: Entry, wire: Wire, clock: ProgressDeadline
    ): ByteString =
        coroutineScope {
            val body = async(start = CoroutineStart.LAZY) {
                val context = currentCoroutineContext()
                val check = {
                    context.ensureActive()
                    clock.check()
                    access.check()
                }
                try {
                    val send: suspend (ByteString) -> Unit = { frame ->
                        check()
                        wire.send(frame, check)
                    }
                    check()
                    if (!request.upload && privilegedDownload != null) {
                        val sendScoped: suspend (ByteString, () -> Unit) -> Unit = { frame, credential ->
                            val guard = { check(); credential() }
                            guard()
                            wire.send(frame, guard)
                        }
                        return@async privilegedDownload.invoke(request, access.files, sendScoped, check, clock::progress, entry::retainFinalGrant)
                    }
                    val claim: (() -> Unit) -> Unit = { action ->
                        access.claim {
                            entry.claim { context.ensureActive(); clock.check(); action() }
                        }
                    }
                    if (request.upload && privilegedMutations != null) {
                        val receipt = privilegedMutations.upload(access.files, request.path, request.size,
                            request.mode, request.createDirs, request.ifMatch, request.expected, transfer = true,
                            ready = { send(TransferFrames.upload(request.size)) }, receive = { wire.receive() },
                            progress = clock::progress, check = check, claim = claim)
                        TransferFrames.success(receipt)
                    } else transferFile(request, access.files, send, { wire.receive() }, check, clock::progress, claim)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TransferFailure) {
                    TransferFrames.error(e.category)
                } catch (e: WorkspaceFailure) {
                    TransferFrames.error(e.message ?: "io_error")
                } catch (_: SecurityException) {
                    TransferFrames.error("permission_denied")
                } catch (_: Exception) {
                    TransferFrames.error("io_error")
                }
            }
            entry.start(body)
            val timer = launch {
                while (true) {
                    val wait = clock.remainingMillis()
                    if (wait <= 0) break
                    delay(wait)
                }
                body.cancel(TransferTimedOut())
            }
            val heartbeat = launch {
                try {
                    while (isActive) {
                        delay(timeouts.heartbeatMs)
                        wire.send(ByteString.EMPTY)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    entry.stop(PeerClosed())
                }
            }
            try {
                body.await()
            } catch (_: TransferRevoked) {
                TransferFrames.error(entry.failure("permission_denied"))
            } catch (_: TransferTimedOut) {
                TransferFrames.error(entry.failure("timeout"))
            } catch (_: TransferOverrun) {
                TransferFrames.error(entry.failure("upload_oversend"))
            } finally {
                timer.cancel()
                heartbeat.cancelAndJoin()
            }
        }

    private class Entry(val upload: Boolean, val rejection: Boolean) {
        private var stopped: CancellationException? = null
        private var active: Job? = null
        private var committed = false
        private var finalGrant: Pair<() -> Unit, AutoCloseable>? = null

        // The retained high-UID grant is forked from the grant of this exact helper request.
        // Closing the helper's pipes does not invalidate a still-authorized, pending final frame.
        @Synchronized fun retainFinalGrant(check: () -> Unit, owner: AutoCloseable) {
            try {
                stopped?.let { throw it }
                require(finalGrant == null)
                finalGrant = check to owner
            } catch (failure: Throwable) {
                owner.close()
                throw failure
            }
        }

        fun checkFinalGrant(required: Boolean) {
            val check = synchronized(this) {
                stopped?.let { throw it }
                finalGrant?.first
            }
            if (required && check == null) throw SecurityException("permission_denied")
            check?.invoke()
            // The Shizuku Binder check may have waited while this stream was revoked.
            synchronized(this) { stopped?.let { throw it } }
        }

        fun releaseFinalGrant() {
            val owner = synchronized(this) { finalGrant?.second.also { finalGrant = null } }
            owner?.close()
        }

        fun start(body: Job) {
            synchronized(this) {
                active = body
                stopped?.let { body.cancel(it) }
            }
            body.start()
        }

        fun stop(reason: CancellationException) {
            val job = synchronized(this) {
                if (stopped != null) return
                stopped = reason
                active
            }
            job?.cancel(reason)
        }

        @Synchronized fun claim(action: () -> Unit) {
            stopped?.let { throw it }
            action()
            committed = true
        }

        @Synchronized fun failure(beforeCommit: String): String =
            if (committed) "commit_unconfirmed" else beforeCommit
    }

    private class TransferRevoked : CancellationException("permission_denied")
    private class TransferOverrun : CancellationException("upload_oversend")
    private class PeerClosed : CancellationException("peer_closed")
}

private class TransferTimedOut : CancellationException("timeout")

private class ProgressDeadline(private val limits: TransferTimeouts) {
    private val started = System.nanoTime()
    @Volatile private var last = started

    fun remainingMillis(): Long {
        val now = System.nanoTime()
        return minOf(limits.totalMs - TimeUnit.NANOSECONDS.toMillis(now - started),
            limits.idleMs - TimeUnit.NANOSECONDS.toMillis(now - last))
    }

    fun check() {
        if (remainingMillis() <= 0) throw TransferTimedOut()
    }

    fun progress() {
        check()
        last = System.nanoTime()
    }
}

/** One RPC request collector serializes all sends and acknowledges each emit, including the terminal frame. */
private class Wire {
    private class Frame(val data: ByteString, val check: (() -> Unit)?) {
        val delivered = CompletableDeferred<Unit>()
    }

    private val outgoing = Channel<Frame>(Channel.RENDEZVOUS)
    private val incoming = Channel<ByteString>(Channel.RENDEZVOUS)
    private val bodyDone = CompletableDeferred<Unit>()

    fun requests(): Flow<IOStreamData> = flow {
        for (frame in outgoing) {
            try {
                frame.check?.invoke()
            } catch (e: Exception) {
                frame.delivered.completeExceptionally(e)
                continue
            }
            try {
                emit(IOStreamData.newBuilder().setData(frame.data).build())
                frame.delivered.complete(Unit)
            } catch (failure: Throwable) {
                frame.delivered.completeExceptionally(failure)
                throw failure
            }
        }
    }

    suspend fun send(data: ByteString, check: (() -> Unit)? = null) {
        val frame = Frame(data, check)
        outgoing.send(frame)
        frame.delivered.await()
    }

    suspend fun accept(data: ByteString) = select<Unit> {
        bodyDone.onAwait { }
        incoming.onSend(data) { }
    }

    suspend fun receive(): ByteString? = incoming.receiveCatching().getOrNull()
    fun finishBody() { bodyDone.complete(Unit) }
    fun halfClose() { outgoing.close() }
    fun disconnect() { incoming.close(); outgoing.cancel() }
}
