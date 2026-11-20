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
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Nezha 文件管理器（TaskType 11）。
 *
 * 本类只负责 IOStream 上的协议状态机；字节从哪里读（[DownloadFileSource]）、
 * 上传内容如何落到目标路径（[UploadTargetWriter]）、高权限 Shell 是否可用
 * （[PrivilegedFileShell]）都由协作者决定。
 */
class FileManager internal constructor(
    private val context: Context,
    private val streamId: String,
    private val openIoStream: (Flow<Nezha.IOStreamData>) -> Flow<Nezha.IOStreamData>,
    private val shell: PrivilegedFileShell = RootFileShell(context),
    private val downloads: DownloadFileSource = ShellDownloadSource(shell),
    private val uploads: UploadTargetWriter = UploadTargetWriter(shell)
) {
    constructor(
        context: Context,
        stub: NezhaServiceCoroutineStub,
        streamId: String
    ) : this(
        context = context,
        streamId = streamId,
        openIoStream = { requests -> stub.iOStream(requests) }
    )

    private companion object {
        /** IOStream StreamID 魔术头（协议规定） */
        val STREAM_MAGIC = byteArrayOf(0xFF.toByte(), 0x05, 0xFF.toByte(), 0x05)

        // ── 二进制协议标识符 ──────────────────────────────────────────────
        val FILE_NAME_IDENTIFIER = byteArrayOf(0x4E, 0x5A, 0x46, 0x4E)
        val FILE_DATA_IDENTIFIER = byteArrayOf(0x4E, 0x5A, 0x54, 0x44)
        val ERROR_IDENTIFIER = byteArrayOf(0x4E, 0x45, 0x52, 0x52)
        val COMPLETE_IDENTIFIER = byteArrayOf(0x4E, 0x5A, 0x55, 0x50)

        const val BUFFER_SIZE = 1024 * 1024
        const val OUTPUT_BUFFER_CAPACITY = 2
        const val DEFAULT_HOME = "/sdcard/"
        const val UPLOAD_HEADER_OFFSET = 1
        const val UPLOAD_SIZE_BYTES = 8
        const val UPLOAD_PATH_OFFSET = UPLOAD_HEADER_OFFSET + UPLOAD_SIZE_BYTES
        const val UPLOAD_MIN_REQUEST_BYTES = UPLOAD_PATH_OFFSET

        /** 目录项名字的长度在协议里只占一个字节，所以名字最多 255 字节。 */
        const val MAX_ENTRY_NAME_BYTES = 255
    }

    private val outputChannel = Channel<Nezha.IOStreamData>(OUTPUT_BUFFER_CAPACITY)
    private val closed = AtomicBoolean(false)

    private sealed interface SessionState {
        data object Idle : SessionState
        data class Uploading(val session: UploadSession) : SessionState

        /**
         * Every later inbound frame is discarded; recovery requires a new session.
         *
         * The protocol has no frame boundary that either side can resynchronize on. After a failed
         * upload the dashboard keeps pushing file content, which must not be read as opcodes. After
         * a download fails past its header the dashboard stays in its "receiving file" state, so
         * anything further this side sent would be appended to that file.
         */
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
                outputChannel.send(headerMsg)
                Logger.i("FileManager: 已发送会话握手帧")

                launch { keepAliveLoop() }

                openIoStream(outputFlow()).collect { ioData ->
                    val bytes = ioData.data.toByteArray()
                    if (bytes.isEmpty()) return@collect

                    when (val state = sessionState) {
                        is SessionState.Uploading -> {
                            handleUploadChunk(state.session, bytes)
                            return@collect
                        }
                        SessionState.Aborted -> return@collect
                        SessionState.Idle -> Unit
                    }

                    when (bytes[0].toInt() and 0xFF) {
                        0x00 -> {
                            val dirPath = String(bytes, 1, bytes.size - 1, Charsets.UTF_8)
                            Logger.i("FileManager: 收到列目录请求")
                            listDir(dirPath)
                        }
                        0x01 -> {
                            val filePath = String(bytes, 1, bytes.size - 1, Charsets.UTF_8)
                            Logger.i("FileManager: 收到下载请求")
                            withContext(Dispatchers.IO) { download(filePath) }
                        }
                        0x02 -> {
                            if (bytes.size < UPLOAD_MIN_REQUEST_BYTES) {
                                abortSession()
                                sendError("上传请求数据无效（数据长度不足 9 字节）；请重新打开文件管理会话")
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

                            // 建会话失败也必须进入排空状态：面板不等 ack 就把整个文件推进了
                            // gRPC 缓冲区，而此刻 sessionState 还是 Idle。若停留在 Idle，后续每
                            // 一块文件内容都会按操作码解释——首字节命中 0x00/0x01/0x02 的概率约
                            // 1.2%，几千块下来就是几十次以二进制垃圾为路径的列目录/下载/建会话。
                            // 超过 100 MiB 的上传（UploadSession.validateDeclaredSize 拒绝）正是
                            // 走这条分支，也正是本状态机要消灭的场景。
                            val session = try {
                                beginUpload(targetPath, fileSize)
                            } catch (e: IllegalArgumentException) {
                                abortSession()
                                Logger.e("FileUpload: 上传请求被拒绝 (Error=${e.javaClass.simpleName})")
                                sendError("${e.message ?: "上传请求无效"}；请重新打开文件管理会话")
                                return@collect
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                abortSession()
                                Logger.e("FileUpload: 无法创建临时缓存文件 (Error=${e.javaClass.simpleName})")
                                sendError("无法创建临时缓存文件: ${e.message}；请重新打开文件管理会话")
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
        UploadSession.validateDeclaredSize(declaredSize)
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
            sendData(buildListDirResponse(responsePath, entries))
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

    /**
     * 发送一个文件：先发 12 字节头（标识 + 声明长度），随后恰好发送声明长度的内容。
     *
     * 面板按声明长度计数，收满才结束接收。因此内容多一个字节或少一个字节都不行：
     * 文件在读取期间变长、变短或读取中断时均报错。头帧一旦发出，
     * 面板就停在"接收文件"状态，此后的失败使本会话进入排空状态（见 [SessionState.Aborted]）。
     */
    private suspend fun download(filePath: String) {
        val declaredSize: Long
        val inputStream: InputStream
        try {
            declaredSize = downloads.size(filePath) ?: return sendError("无法获取文件信息: $filePath")
            if (declaredSize <= 0L) return sendError("请求的文件为空")
            inputStream = downloads.open(filePath) ?: return sendError("无法打开文件: $filePath（权限不足）")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("FileManager: 下载失败 (Error=${e.javaClass.simpleName})")
            return sendError("下载失败: ${e.message}")
        }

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
                    val headerBuf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                    headerBuf.put(FILE_DATA_IDENTIFIER)
                    headerBuf.putLong(declaredSize)
                    headerSent = true
                    sendData(headerBuf.array())

                    val buffer = ByteArray(BUFFER_SIZE)
                    var remaining = declaredSize
                    while (remaining > 0) {
                        val wanted = minOf(buffer.size.toLong(), remaining).toInt()
                        val bytesRead = withContext(Dispatchers.IO) {
                            inputStream.read(buffer, 0, wanted)
                        }
                        if (bytesRead == -1) throw IOException("文件内容少于声明长度")
                        if (bytesRead > 0) {
                            remaining -= bytesRead
                            if (remaining == 0L) {
                                if (inputStream.read() != -1) throw IOException("读取期间文件长度发生变化")
                                downloads.verifyComplete(inputStream)
                            }
                            sendData(buffer.copyOf(bytesRead))
                        }
                    }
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
            if (headerSent) {
                abortSession()
                sendError("下载失败: ${e.message}；请重新打开文件管理会话")
            } else {
                sendError("下载失败: ${e.message}")
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { closeInputStream() }
        }
    }

    private suspend fun handleUploadChunk(session: UploadSession, data: ByteArray) {
        try {
            when (val result = withContext(Dispatchers.IO) { session.writeChunk(data) }) {
                UploadWriteResult.AwaitingMore -> return
                UploadWriteResult.Complete -> completeUpload(session)
                is UploadWriteResult.Rejected -> {
                    abortSession()
                    Logger.e("FileUpload: 上传校验失败 (Error=DeclaredSizeExceeded)")
                    sendError("${result.message}；请重新打开文件管理会话")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            abortSession()
            Logger.e("FileUpload: 写入缓存文件失败 (Error=${e.javaClass.simpleName})")
            sendError("写入文件失败: ${e.message}；请重新打开文件管理会话")
        }
    }

    private suspend fun completeUpload(session: UploadSession) {
        var saved = false
        try {
            withContext(Dispatchers.IO) {
                session.close()
            }
            Logger.i("FileUpload: 缓存完成，正在保存")
            val saveFailure = uploads.save(session.cacheFile, session.targetPath)
            if (saveFailure == null) {
                saved = true
                sendData(COMPLETE_IDENTIFIER)
                Logger.i("FileUpload: 文件上传完成")
            } else {
                sessionState = SessionState.Aborted
                sendError("文件保存失败（$saveFailure），请检查目标类型、权限和剩余空间: ${session.targetPath}；请重新打开文件管理会话")
                Logger.e("FileUpload: 无法保存到目标路径")
            }
        } finally {
            sessionState = if (saved) SessionState.Idle else SessionState.Aborted
            session.abort()
        }
    }

    /** 本会话后续所有入站帧只排空，重新打开文件管理器后才能接收新指令；进行中的上传一并丢弃。 */
    private fun abortSession() {
        val session = (sessionState as? SessionState.Uploading)?.session
        sessionState = SessionState.Aborted
        session?.abort()
    }

    private data class FileEntry(val name: String, val isDir: Boolean)

    private fun buildListDirResponse(dir: String, entries: List<FileEntry>): ByteArray {
        val bos = ByteArrayOutputStream(1024)
        val pathBytes = dir.toByteArray(Charsets.UTF_8)
        bos.write(FILE_NAME_IDENTIFIER)
        val pathLenBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
        pathLenBuf.putInt(pathBytes.size)
        bos.write(pathLenBuf.array())
        bos.write(pathBytes)

        for (entry in entries) {
            val nameBytes = truncateUtf8(entry.name, MAX_ENTRY_NAME_BYTES)
            bos.write(if (entry.isDir) 1 else 0)
            bos.write(nameBytes.size)
            bos.write(nameBytes, 0, nameBytes.size)
        }
        return bos.toByteArray()
    }

    private fun outputFlow(): Flow<Nezha.IOStreamData> = flow {
        for (data in outputChannel) { emit(data) }
    }

    private suspend fun keepAliveLoop() {
        try {
            while (!closed.get()) {
                delay(30_000)
                if (closed.get()) break
                outputChannel.send(
                    Nezha.IOStreamData.newBuilder()
                        .setData(ByteString.EMPTY)
                        .build()
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    private suspend fun sendData(data: ByteArray) {
        if (closed.get()) return
        try {
            outputChannel.send(
                Nezha.IOStreamData.newBuilder()
                    .setData(ByteString.copyFrom(data))
                    .build()
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    private suspend fun sendError(message: String) {
        Logger.e("FileManager: 向面板报告操作失败")
        val errorBytes = ERROR_IDENTIFIER + message.toByteArray(Charsets.UTF_8)
        sendData(errorBytes)
    }

    private fun close() {
        if (closed.getAndSet(true)) return
        Logger.i("FileManager: 正在关闭文件管理会话")
        abortSession()
        outputChannel.close()
    }


}

/**
 * 按 UTF-8 字节上限截断 [value]，且不切开多字节序列。
 *
 * 原实现是 `nameBytes.size.coerceAtMost(255)`：一个 3 字节的汉字正好跨过上限时会被截掉
 * 一半，面板收到的是无法解码的字节，整个名字都变成乱码。上限本身是协议要求的
 * （长度只占一个字节），所以只能在字节层面逼近它，不能改成按字符数截断。
 *
 * UTF-8 的续接字节固定是 `10xxxxxx`，从上限处向前回退到第一个非续接字节，
 * 就是离上限最近的合法字符边界。
 */
internal fun truncateUtf8(value: String, maxBytes: Int): ByteArray {
    val bytes = value.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return bytes
    if (maxBytes <= 0) return ByteArray(0)

    var end = maxBytes
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
    return bytes.copyOf(end)
}
