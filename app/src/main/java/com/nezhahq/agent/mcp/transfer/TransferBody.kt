package com.nezhahq.agent.mcp.transfer

import com.google.protobuf.ByteString
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import java.io.IOException
import java.security.MessageDigest

internal class TransferFailure(val category: String) : IOException(category)

/** Callbacks are non-buffering. The caller owns transport, file handles and deadline checks. */
internal suspend fun receiveUpload(
    size: Long,
    receive: suspend () -> ByteString?,
    write: suspend (ByteArray) -> Unit,
    progress: () -> Unit
) {
    var remaining = size
    while (remaining > 0) {
        val chunk = receive() ?: throw TransferFailure("unexpected_eof")
        val count = chunk.size()
        if (count == 0) continue
        if (count > TransferFrames.MAX_FRAME || count > remaining) throw TransferFailure("upload_oversend")
        write(chunk.toByteArray())
        remaining -= count
        progress()
    }
}

internal suspend fun sendDownload(
    size: Long,
    read: suspend (ByteArray) -> Int,
    send: suspend (ByteString) -> Unit,
    progress: () -> Unit
): ByteArray {
    if (size !in 0..MAX_TRANSFER_BYTES) throw TransferFailure("size_out_of_range")
    send(TransferFrames.download(size))
    val buffer = ByteArray(TransferFrames.CHUNK_BYTES)
    val hash = MessageDigest.getInstance("SHA-256")
    var remaining = size
    while (true) {
        val n = read(buffer)
        if (n == -1) break
        if (n !in 1..buffer.size || n > remaining) throw TransferFailure("source_changed")
        send(TransferFrames.chunk(buffer, n))
        hash.update(buffer, 0, n)
        remaining -= n
        progress()
    }
    if (remaining != 0L) throw TransferFailure("source_changed")
    return hash.digest()
}

internal suspend fun transferFile(
    request: TransferRequest,
    files: WorkspaceFiles,
    send: suspend (ByteString) -> Unit,
    receive: suspend () -> ByteString?,
    check: () -> Unit,
    progress: () -> Unit,
    claim: (() -> Unit) -> Unit
): ByteString {
    check()
    return if (request.upload) {
        files.openUpload(request.path, request.size, request.mode, request.createDirs, request.ifMatch, check).use { upload ->
            send(TransferFrames.upload(request.size))
            receiveUpload(request.size, receive, { upload.write(it) }, progress)
            check()
            val receipt = upload.commit(request.expected, claim)
            TransferFrames.success(receipt)
        }
    } else {
        files.openDownload(request.path, check).use { download ->
            val hash = sendDownload(download.size, { buffer -> check(); download.read(buffer) }, send, progress)
            check()
            TransferFrames.success(download.size, hash)
        }
    }
}
