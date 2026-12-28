package com.nezhahq.agent.executor

import android.content.Context
import com.nezhahq.agent.util.Logger
import com.google.protobuf.ByteString
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import proto.Nezha
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Nezha 文件管理器（TaskType 11）。
 *
 * IOStream 默认使用旧版协议。协商到 v2 后，目录列表分页发送，下载使用显式数据帧和结束帧。
 * 文件读取、上传落盘和高权限访问分别交给 [DownloadFileSource]、[UploadTargetWriter] 和
 * [PrivilegedFileShell]。
 */
class FileManager internal constructor(
    private val context: Context,
    private val streamId: String,
    private val openIoStream: (Flow<Nezha.IOStreamData>) -> Flow<Nezha.IOStreamData>,
    private val shell: PrivilegedFileShell = RootFileShell(context),
    private val downloads: DownloadFileSource = ShellDownloadSource(shell),
    private val uploads: UploadTargetWriter = UploadTargetWriter(shell),
    private val progressTimeoutMillis: Long = 30_000L
) {
    constructor(
        context: Context,
        stub: NezhaServiceCoroutineStub,
        streamId: String
    ) : this(
        context = context,
        streamId = streamId,
        openIoStream = { requests -> fileManagerRpc(stub, requests) }
    )

    private companion object {
        /** IOStream StreamID 魔术头（协议规定） */
        val STREAM_MAGIC = byteArrayOf(0xFF.toByte(), 0x05, 0xFF.toByte(), 0x05)

        // ── 二进制协议标识符 ──────────────────────────────────────────────
        val FILE_NAME_IDENTIFIER = "NZFN".toByteArray()
        val FILE_DATA_IDENTIFIER = "NZTD".toByteArray()
        val HELLO_IDENTIFIER = "NZHI".toByteArray()
        val LIST_PAGE_IDENTIFIER = "NZL2".toByteArray()
        val DOWNLOAD_CHUNK_IDENTIFIER = "NZDC".toByteArray()
        val DOWNLOAD_END_IDENTIFIER = "NZDE".toByteArray()
        val ERROR_IDENTIFIER = "NERR".toByteArray()
        val COMPLETE_IDENTIFIER = "NZUP".toByteArray()
        val LEGACY_DOWNLOAD_ERROR = ERROR_IDENTIFIER + "下载失败，请重新打开文件管理会话".toByteArray()

        const val BUFFER_SIZE = 1024 * 1024
        const val OUTPUT_BUFFER_CAPACITY = 2
        const val FINAL_FRAME_GRACE_MS = 5_000L
        const val DEFAULT_HOME = "/sdcard/"
        const val UPLOAD_HEADER_OFFSET = 1
        const val UPLOAD_SIZE_BYTES = 8
        const val UPLOAD_PATH_OFFSET = UPLOAD_HEADER_OFFSET + UPLOAD_SIZE_BYTES
        const val UPLOAD_MIN_REQUEST_BYTES = UPLOAD_PATH_OFFSET
    }

    private data class Outgoing(val data: Nezha.IOStreamData, val delivered: CompletableDeferred<Unit>? = null)
    private val outputChannel = Channel<Outgoing>(OUTPUT_BUFFER_CAPACITY)
    @Volatile private var lastProgress: Long? = null
    private val closed = AtomicBoolean(false)
    private val ending = CompletableDeferred<Unit>()
    private var framed = false

    private sealed interface SessionState {
        data object Idle : SessionState
        data class Uploading(val session: UploadSession) : SessionState
        data class DrainingUpload(val remaining: Long, val error: String) : SessionState

        /** A malformed upload or incomplete legacy download has lost the command boundary. */
        data object Aborted : SessionState
    }

    @Volatile private var sessionState: SessionState = SessionState.Idle

    suspend fun run() {
        try {
            resourceSessionScope(::close) session@{
                val header = STREAM_MAGIC + streamId.toByteArray(Charsets.UTF_8)
                val headerMsg = Nezha.IOStreamData.newBuilder()
                    .setData(ByteString.copyFrom(header))
                    .build()
                outputChannel.send(Outgoing(headerMsg))
                Logger.i("FileManager: 已发送会话握手帧")

                launch { keepAliveLoop() }
                launch(Dispatchers.Default) {
                    while (isActive) {
                        delay((progressTimeoutMillis / 4).coerceAtLeast(1))
                        val last = lastProgress ?: continue
                        if ((System.nanoTime() - last) / 1_000_000 >= progressTimeoutMillis && lastProgress == last) {
                            Logger.i("FileManager: 文件传输无进展，会话已结束")
                            this@session.cancel("File transfer progress deadline")
                            return@launch
                        }
                    }
                }
                launch {
                    ending.await()
                    delay(FINAL_FRAME_GRACE_MS)
                    this@session.cancel() // A peer that ignores the half-close must release its slot too.
                }

                openIoStream(outputFlow()).collect { ioData ->
                    val payload = ioData.data
                    if (payload.isEmpty) return@collect
                    when (val state = sessionState) {
                        is SessionState.Uploading -> {
                            handleUploadChunk(state.session, payload.toByteArray())
                            return@collect
                        }
                        is SessionState.DrainingUpload -> {
                            lastProgress = System.nanoTime()
                            rejectUpload(state.remaining - payload.size(), state.error)
                            return@collect
                        }
                        SessionState.Aborted -> return@collect
                        SessionState.Idle -> Unit
                    }

                    val bytes = payload.toByteArray()
                    when (bytes[0].toInt() and 0xFF) {
                        0x03 -> {
                            if (bytes.size < 2) {
                                sendError("协商请求缺少版本号")
                            } else {
                                val version = if ((bytes[1].toInt() and 0xFF) >= 2) 2 else 1
                                // 与上游一致，同一会话启用分帧后保持到关闭。
                                if (version == 2) framed = true
                                sendData(HELLO_IDENTIFIER + version.toByte())
                            }
                        }
                        0x00 -> {
                            val dirPath = String(bytes, 1, bytes.size - 1, Charsets.UTF_8)
                            Logger.i("FileManager: 收到列目录请求")
                            listDir(dirPath)
                        }
                        0x01 -> {
                            val filePath = String(bytes, 1, bytes.size - 1, Charsets.UTF_8)
                            Logger.i("FileManager: 收到下载请求")
                            lastProgress = System.nanoTime()
                            try { withContext(Dispatchers.IO) { download(filePath) } }
                            finally { lastProgress = null }
                        }
                        0x02 -> {
                            if (bytes.size < UPLOAD_MIN_REQUEST_BYTES) {
                                finishWithError(ERROR_IDENTIFIER + "上传请求头不完整，请重新打开文件管理会话".toByteArray())
                                return@collect
                            }
                            val fileSize = ByteBuffer.wrap(bytes, UPLOAD_HEADER_OFFSET, UPLOAD_SIZE_BYTES)
                                .order(ByteOrder.BIG_ENDIAN).long
                            val targetPath = String(
                                bytes,
                                UPLOAD_PATH_OFFSET,
                                bytes.size - UPLOAD_PATH_OFFSET,
                                Charsets.UTF_8
                            )
                            Logger.i("FileUpload: 收到上传请求")

                            try {
                                UploadSession.validateDeclaredSize(fileSize)
                            } catch (e: IllegalArgumentException) {
                                Logger.e("FileUpload: 上传请求被拒绝 (Error=${e.javaClass.simpleName})")
                                finishWithError(ERROR_IDENTIFIER + (e.message ?: "上传请求无效").toByteArray())
                                return@collect
                            }
                            lastProgress = System.nanoTime()
                            val session = try {
                                beginUpload(targetPath, fileSize)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Logger.e("FileUpload: 无法创建临时缓存文件 (Error=${e.javaClass.simpleName})")
                                rejectUpload(fileSize, "无法创建临时缓存文件")
                                return@collect
                            }

                            if (session.isComplete) {
                                completeUpload(session)
                            }
                        }
                    }
                }
                this@session.cancel()
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
        } catch (e: Exception) {
            Logger.i("FileManager: 文件管理器会话结束 (Error=${e.javaClass.simpleName})")
        }
    }

    private suspend fun beginUpload(
        targetPath: String,
        declaredSize: Long
    ): UploadSession = withContext(Dispatchers.IO) {
        val cacheFile = File.createTempFile("nezha_upload_", ".tmp", context.cacheDir)
        try {
            UploadSession.create(targetPath, declaredSize, cacheFile).also {
                sessionState = SessionState.Uploading(it)
            }
        } catch (e: Exception) {
            try {
                cacheFile.delete()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    private suspend fun listDir(requestedDir: String) = withContext(Dispatchers.IO) {
        val requested = requestedDir.ifEmpty { DEFAULT_HOME }
        val privileged = shell.isAuthorized()
        for (path in listOf(requested, DEFAULT_HOME).distinct()) {
            val entries = readDirectory(path, privileged) ?: continue
            val responsePath = if (path.endsWith('/')) path else "$path/"
            sendDirectory(responsePath, entries)
            return@withContext
        }
        sendError("无法访问目录: $requestedDir（也无法回退到 $DEFAULT_HOME）")
    }

    private suspend fun readDirectory(path: String, privileged: Boolean): List<FileEntry>? {
        // Prefer the elevated view because scoped storage can return only the visible entries.
        if (privileged) {
            val result = shell.run(shell.directoryListCommand(path), 5_000)
            if (result.successful) parseDirectoryEntries(result.output)?.let { return it }
        }
        return File(path).listFiles()?.map { FileEntry(it.name, it.isDirectory) }
    }

    private fun parseDirectoryEntries(output: String): List<FileEntry>? {
        if (output.isEmpty()) return emptyList()
        if (output.last() != '\u0000') return null
        return output.dropLast(1).split('\u0000').map { record ->
            if (record.length < 2 || (record[0] != '0' && record[0] != '1')) return null
            FileEntry(record.substring(1), record[0] == '1')
        }
    }

    private suspend fun download(filePath: String) {
        val opened = try {
            downloads.open(filePath) ?: return sendError("无法打开文件: $filePath（权限不足）")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("FileManager: 下载失败 (Error=${e.javaClass.simpleName})")
            return sendError("下载失败: ${e.message}")
        }

        val inputStream = opened.input
        var declaredSize = 0L
        var headerSent = false
        val closeLock = Any()
        var streamClosed = false
        fun closeInputStream() {
            synchronized(closeLock) {
                if (streamClosed) return
                streamClosed = true
                try {
                    inputStream.close()
                } catch (e: Exception) {
                    Logger.e("FileManager: 关闭下载流失败 (Error=${e.javaClass.simpleName})")
                }
            }
        }
        try {
            coroutineScope {
                val cancellationCloser = launch(
                    context = Dispatchers.IO,
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) {
                            closeInputStream()
                        }
                    }
                }
                try {
                    declaredSize = opened.readLength()
                    if (declaredSize < 0 || (declaredSize == 0L && !framed)) {
                        sendError("请求的文件大小无效或为空")
                        return@coroutineScope
                    }
                    // 面板 Worker 收到零长度头就交付空文件。
                    if (declaredSize == 0L) verifyDownloadEnd(inputStream)
                    headerSent = true
                    sendData(sizeFrame(FILE_DATA_IDENTIFIER, declaredSize), awaitDelivery = false)
                    sendDownloadContent(inputStream, declaredSize)
                    Logger.i("FileManager: 文件下载完成")
                } finally {
                    cancellationCloser.cancel()
                    withContext(NonCancellable + Dispatchers.IO) {
                        closeInputStream()
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.e("FileManager: 下载失败 (Error=${e.javaClass.simpleName})")
            if (headerSent && !framed) {
                // 旧面板把长于 16 KiB 或等于剩余长度的帧作为正文。已发的非末片均为整 1 MiB。
                val lengthCollision = declaredSize % BUFFER_SIZE == LEGACY_DOWNLOAD_ERROR.size.toLong()
                finishWithError(if (lengthCollision) LEGACY_DOWNLOAD_ERROR + "。".toByteArray() else LEGACY_DOWNLOAD_ERROR)
            } else {
                sendError("下载失败: ${e.message ?: "无法读取文件信息或内容"}")
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { closeInputStream() }
        }
    }

    private fun sizeFrame(identifier: ByteArray, size: Long): ByteArray =
        ByteBuffer.allocate(identifier.size + Long.SIZE_BYTES).put(identifier).putLong(size).array()

    private suspend fun verifyDownloadEnd(input: InputStream) {
        if (input.read() != -1) throw IOException("读取期间文件长度发生变化")
        downloads.verifyComplete(input)
    }

    private suspend fun sendDownloadContent(input: InputStream, declaredSize: Long) {
        val prefix = if (framed) DOWNLOAD_CHUNK_IDENTIFIER.size else 0
        val buffer = ByteArray(minOf(BUFFER_SIZE.toLong() - prefix, declaredSize).toInt() + prefix)
        if (framed) DOWNLOAD_CHUNK_IDENTIFIER.copyInto(buffer)
        var remaining = declaredSize
        while (remaining > 0) {
            val count = minOf(remaining, (buffer.size - prefix).toLong()).toInt()
            var filled = 0
            while (filled < count) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer, prefix + filled, count - filled)
                if (read <= 0) throw IOException("文件内容少于声明长度")
                filled += read
                lastProgress = System.nanoTime()
            }
            remaining -= count
            if (remaining == 0L) {
                // 旧面板收满字节就标记成功，必须先确认 EOF 和高权限子进程的退出状态。
                verifyDownloadEnd(input)
            }
            sendData(buffer, prefix + count, awaitDelivery = !framed && remaining == 0L)
        }
        if (framed) sendData(sizeFrame(DOWNLOAD_END_IDENTIFIER, declaredSize))
    }

    private suspend fun handleUploadChunk(session: UploadSession, data: ByteArray) {
        // Once this frame has arrived, all its bytes count towards the wire length even if local I/O fails.
        val remaining = session.declaredSize - session.received - data.size
        val result = try {
            withContext(Dispatchers.IO) { session.writeChunk(data) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("FileUpload: 写入缓存文件失败 (Error=${e.javaClass.simpleName})")
            rejectUpload(remaining, "写入缓存文件失败")
            return
        }
        when (result) {
            UploadWriteResult.AwaitingMore -> lastProgress = System.nanoTime()
            UploadWriteResult.Complete -> completeUpload(session)
            is UploadWriteResult.Rejected -> rejectUpload(remaining, result.message)
        }
    }

    /** Upstream sends raw upload frames until it sees an error. Report it only at the body boundary. */
    private suspend fun rejectUpload(remaining: Long, error: String) {
        if (remaining < 0) {
            finishWithError(ERROR_IDENTIFIER + "$error；请重新打开文件管理会话".toByteArray())
            return
        }
        (sessionState as? SessionState.Uploading)?.session?.abort()
        if (remaining == 0L) {
            sessionState = SessionState.Idle
            sendError(error)
            lastProgress = null
        } else {
            sessionState = SessionState.DrainingUpload(remaining, error)
        }
    }

    private suspend fun completeUpload(session: UploadSession) {
        // The peer has delivered the whole body. Saving has a separate cancellation/IO owner.
        lastProgress = null
        val failure = try {
            withContext(Dispatchers.IO) { session.close() }
            uploads.save(session.cacheFile, session.targetPath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("FileUpload: 保存失败 (Error=${e.javaClass.simpleName})")
            "写入失败"
        } finally {
            sessionState = SessionState.Idle
            session.abort()
        }
        lastProgress = System.nanoTime()
        try {
            if (failure == null) sendData(COMPLETE_IDENTIFIER) else sendError("文件保存失败（$failure）")
        } finally { lastProgress = null }
    }

    /** 本会话后续所有入站帧只排空，重新打开文件管理器后才能接收新指令；进行中的上传一并丢弃。 */
    private fun abortSession() {
        val session = (sessionState as? SessionState.Uploading)?.session
        sessionState = SessionState.Aborted
        session?.abort()
    }

    /** Queue the final error and end the request flow so gRPC sends it before its half-close. */
    private suspend fun finishWithError(frame: ByteArray) {
        abortSession()
        ending.complete(Unit)
        sendData(frame)
        close()
    }

    private data class FileEntry(val name: String, val isDir: Boolean)

    private suspend fun sendDirectory(dir: String, entries: List<FileEntry>) {
        val pathBytes = dir.toByteArray(Charsets.UTF_8)
        val headerSize = if (framed) 9 else 8
        if (framed && pathBytes.size > BUFFER_SIZE - headerSize) return sendError("目录路径过长")
        val buffer = ByteArrayOutputStream(1024)
        val output = DataOutputStream(buffer)
        fun beginPage() {
            buffer.reset()
            output.write(if (framed) LIST_PAGE_IDENTIFIER else FILE_NAME_IDENTIFIER)
            if (framed) output.writeByte(0)
            output.writeInt(pathBytes.size)
            output.write(pathBytes)
        }

        beginPage()
        for (entry in entries) {
            val name = entry.name.toByteArray(Charsets.UTF_8)
            if (framed) {
                val entrySize = 3 + name.size
                if (name.size > 0xffff || entrySize > BUFFER_SIZE - headerSize - pathBytes.size) continue
                if (entrySize > BUFFER_SIZE - buffer.size()) {
                    sendData(buffer.toByteArray())
                    beginPage()
                }
                output.writeByte(if (entry.isDir) 1 else 0)
                output.writeShort(name.size)
            } else {
                if (name.size > 0xff) continue
                output.writeByte(if (entry.isDir) 1 else 0)
                output.writeByte(name.size)
            }
            output.write(name)
        }
        val last = buffer.toByteArray()
        if (framed) last[LIST_PAGE_IDENTIFIER.size] = 1
        sendData(last)
    }

    private fun outputFlow(): Flow<Nezha.IOStreamData> = flow {
        for (outgoing in outputChannel) {
            emit(outgoing.data)
            outgoing.delivered?.complete(Unit)
        }
    }

    private suspend fun keepAliveLoop() {
        try {
            while (!closed.get()) {
                delay(30_000)
                if (closed.get()) break
                outputChannel.send(Outgoing(
                    Nezha.IOStreamData.newBuilder()
                        .setData(ByteString.EMPTY)
                        .build()
                ))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    private suspend fun sendData(data: ByteArray, size: Int = data.size, awaitDelivery: Boolean = true) {
        if (closed.get()) return
        try {
            // A bounded queue alone cannot detect a non-reading peer when the last frame fits.
            val delivery = if (awaitDelivery && lastProgress != null) CompletableDeferred<Unit>() else null
            outputChannel.send(Outgoing(
                Nezha.IOStreamData.newBuilder()
                    .setData(ByteString.copyFrom(data, 0, size))
                    .build(), delivery
            ))
            if (delivery != null) {
                delivery.await()
                lastProgress = System.nanoTime()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    private suspend fun sendError(message: String) {
        Logger.e("FileManager: 向面板报告操作失败")
        val errorBytes = ERROR_IDENTIFIER + truncateUtf8(message, BUFFER_SIZE - ERROR_IDENTIFIER.size)
        sendData(errorBytes)
    }

    private fun close() {
        if (closed.getAndSet(true)) return
        Logger.i("FileManager: 正在关闭文件管理会话")
        abortSession()
        outputChannel.close()
    }


}

/** 让错误信息完整落在一个中继帧内，保留合法的 UTF-8 前缀。 */
internal fun truncateUtf8(value: String, maxBytes: Int): ByteArray {
    val bytes = value.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return bytes
    if (maxBytes <= 0) return ByteArray(0)

    var end = maxBytes
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
    return bytes.copyOf(end)
}
