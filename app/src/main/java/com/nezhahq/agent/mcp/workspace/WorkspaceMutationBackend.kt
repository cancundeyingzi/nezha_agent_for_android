package com.nezhahq.agent.mcp.workspace

import com.nezhahq.agent.core.mcp.*
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability
import com.nezhahq.agent.mcp.*
import com.nezhahq.agent.mcp.transport.OwnedMcpResult
import com.google.protobuf.ByteString
import com.nezhahq.agent.mcp.privileged.PrivilegedWorkspaceMutations
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import proto.Nezha.Task

internal class WorkspaceMutationBackend(
    private val bind: (RemoteCapability, RemoteCapabilities) -> R2WorkspaceAccess,
    private val privileged: PrivilegedWorkspaceMutations? = null
) : McpMutationBackend {
    private val encoder = McpResultEncoder()

    override suspend fun execute(task: Task, capabilities: RemoteCapabilities, permit: McpMutationPermit,
                                 reserveResult: suspend (Long) -> AutoCloseable): OwnedMcpResult {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(McpLimits.DEFAULT_FILE_TIMEOUT_SECONDS)
        val context = currentCoroutineContext()
        val reservation = reserveResult(1024)
        try {
            val parsed = McpRequestParser.parse(task.type, task.data)
            val result = when (parsed) {
                is McpParseResult.Invalid -> encoder.parseFailure(task.id, task.type, parsed.issue)
                McpParseResult.Unsupported -> encoder.unsupported(task.id, task.type)
                is McpParseResult.Parsed -> when (val prepared = McpRequestRules.prepare(parsed.request)) {
                    is McpValidation.Invalid -> encoder.businessError(task.id, task.type, prepared.error)
                    is McpValidation.Valid -> {
                        val outcome = try {
                            operate(prepared.request, capabilities, permit) {
                                context.ensureActive()
                                if (System.nanoTime() - deadline >= 0) throw WorkspaceFailure("timeout")
                            }
                        } catch (failure: WorkspaceFailure) {
                            if (prepared.request is FsDeleteRequest)
                                FsDeleteResult(maxOf(permit.deletedCount, failure.deletedCount), failure.message)
                            else FsWriteResult(error = failure.message)
                        }
                        encoder.encode(task.id, task.type, outcome)
                    }
                }
            }
            return OwnedMcpResult(result, reservation)
        } catch (failure: Throwable) {
            reservation.close()
            throw failure
        }
    }

    private suspend fun operate(request: McpRequest, grants: RemoteCapabilities, permit: McpMutationPermit,
                        checkTime: () -> Unit): McpResult {
        val capability = if (request is FsDeleteRequest && request.recursive) RemoteCapability.MCP_RECURSIVE_DELETE
            else request.family.capability
        if (capability == RemoteCapability.MCP_RECURSIVE_DELETE) permit.requireRecursiveDelete()
        permit.check()
        val access = bind(capability, grants)
        val check = { checkTime(); permit.check(); access.check() }
        val claim: (() -> Unit) -> Unit = { action ->
            access.claim { permit.commit { checkTime(); action() } }
        }
        check()
        return when (request) {
            is FsWriteRequest -> {
                val bytes = decodeWriteContent(request)
                val receipt = if (privileged != null) {
                    var pending: ByteString? = ByteString.copyFrom(bytes)
                    privileged.upload(access.files, request.path, bytes.size.toLong(), request.mode?.toInt(8),
                        request.createDirs, request.ifMatchSha256, null, transfer = false, ready = {},
                        receive = { pending.also { pending = null } }, progress = {}, check = check, claim = claim)
                } else access.files.openUpload(request.path, bytes.size.toLong(), request.mode?.toInt(8),
                    request.createDirs, request.ifMatchSha256, check).use { upload ->
                    upload.write(bytes)
                    upload.commit(claim = claim)
                }
                FsWriteResult(receipt.size, receipt.sha256)
            }
            is FsDeleteRequest -> {
                if (privileged != null) {
                    fun authorize(final: Boolean, action: () -> Unit) {
                        access.claim { permit.allowRemoteDelete(final) { checkTime(); action() } }
                    }
                    return FsDeleteResult(privileged.delete(access.files, request.path, request.recursive, check,
                        { authorize(false, it) }, { authorize(true, it) }, permit::confirmRemoteDelete,
                        uncertain = permit::remoteDeleteUnconfirmed,
                        rejected = permit::rejectRemoteDelete))
                }
                val removeOne: (() -> Unit) -> Unit = { action ->
                    access.claim { permit.removeOne { checkTime(); action() } }
                }
                FsDeleteResult(access.files.delete(request.path, request.recursive, check, removeOne, claim))
            }
            else -> throw WorkspaceFailure("invalid_argument")
        }
    }
}

@OptIn(ExperimentalEncodingApi::class)
internal fun decodeWriteContent(request: FsWriteRequest): ByteArray {
    val limit = 512 * 1024
    val text = request.content ?: throw WorkspaceFailure("content required")
    if (request.encoding != "base64") {
        if (utf8BytesUpTo(text, limit.toLong()) > limit) throw WorkspaceFailure("content too large; use fs.transfer")
        return text.toByteArray(Charsets.UTF_8)
    }
    if (text.length > (limit + 2) / 3 * 4) throw WorkspaceFailure("content too large; use fs.transfer")
    val bytes = try { Base64.decode(text) } catch (_: IllegalArgumentException) {
        throw WorkspaceFailure("invalid base64")
    }
    if (bytes.size > limit) throw WorkspaceFailure("content too large; use fs.transfer")
    return bytes
}
