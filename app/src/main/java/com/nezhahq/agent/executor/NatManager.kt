package com.nezhahq.agent.executor

import com.nezhahq.agent.util.Logger
import com.nezhahq.agent.util.TcpConnector
import com.google.protobuf.ByteString
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import okio.buffer
import okio.sink
import proto.Nezha
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * NAT 内网穿透管理器（符合 Nezha V1 协议）。
 *
 * ## 安全与性能优化
 * - 结构化生命周期：取消时先关闭 Socket，再等待阻塞读取协程结束。
 * - 有界输出：限制本地读取领先于 gRPC 发送的帧数。
 * - 连接保护：本地目标连接支持协程取消并设置绝对超时。
 * - IPv6 容错：解析目标 Host 时增加对 IPv6 安全括号[] 的去除兼容。
 */
class NatManager internal constructor(
    private val stub: NezhaServiceCoroutineStub,
    private val streamId: String,
    private val host: String,
    private val tcpConnector: TcpConnector,
    private val drainTimeoutMillis: Long = 30_000,
    private val writeTimeoutMillis: Long = 60_000
) {
    constructor(stub: NezhaServiceCoroutineStub, streamId: String, host: String) :
        this(stub, streamId, host, TcpConnector.shared)

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val INPUT_BUFFER_CAPACITY = 8
        const val OUTPUT_BUFFER_CAPACITY = 8
        val STREAM_MAGIC = byteArrayOf(0xFF.toByte(), 0x05, 0xFF.toByte(), 0x05)
    }

    @Volatile private var socket: Socket? = null
    @Volatile private var socketInput: InputStream? = null
    @Volatile private var socketOutput: OutputStream? = null
    private val inputChannel = Channel<ByteArray>(INPUT_BUFFER_CAPACITY)
    private val outputChannel = Channel<Nezha.IOStreamData>(OUTPUT_BUFFER_CAPACITY)
    private val closed = AtomicBoolean(false)

    suspend fun run() {
        try {
            resourceSessionScope(::close) session@{
                // 1. 发送 StreamID 握手帧
                val header = STREAM_MAGIC + streamId.toByteArray(Charsets.UTF_8)
                val headerMsg = Nezha.IOStreamData.newBuilder()
                    .setData(ByteString.copyFrom(header))
                    .build()
                outputChannel.send(headerMsg)
                Logger.i("NatManager: 已发送 StreamID 握手帧")

                // 2. 建立到目标 Host 的本地 TCP Socket 连接
                connectToTarget()
                Logger.i("NatManager: 已成功连接到本地目标")

                val heartbeat = launch { keepAliveLoop() }
                launch(Dispatchers.IO) {
                    try {
                        if (readLocalLoop()) {
                            // TCP EOF only ends this direction. Let gRPC consume queued frames
                            // and half-close the request before waiting for the peer to finish.
                            heartbeat.cancelAndJoin()
                            outputChannel.close()
                            delay(drainTimeoutMillis)
                        }
                    } finally {
                        this@session.cancel()
                    }
                }

                // 单写者顺序写入 Socket；有界队列避免远端输入无限堆积。
                val writer = launch(Dispatchers.IO) {
                    try {
                        writeLocalLoop()
                    } finally {
                        this@session.cancel()
                    }
                }

                // 建立 IOStream 双向流持续接收数据（阻塞当前协程）
                stub.iOStream(outputFlow()).collect { ioData ->
                    val bytes = ioData.data.toByteArray()
                    if (bytes.isNotEmpty()) {
                        inputChannel.send(bytes)
                    }
                }

                // A clean RPC end may leave bytes queued for the socket. Bound the wait
                // so resourceSessionScope closes a stalled socket before joining the writer.
                inputChannel.close()
                withTimeoutOrNull(drainTimeoutMillis) { writer.join() }
                this@session.cancel()
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
        } catch (e: Exception) {
            Logger.i("NatManager: NAT 会话出现异常或自行结束 (Error=${e.javaClass.simpleName})")
        }
    }

    private suspend fun connectToTarget() {
        val (targetHost, targetPort) = parseHostPort(host)
        try {
            val candidate = tcpConnector.connect(targetHost, targetPort, CONNECT_TIMEOUT_MS.toLong())
            socket = candidate
            // close() can win while connect's result is being handed to this session.
            if (closed.get()) {
                candidate.close()
                throw CancellationException("NAT session is closed")
            }
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                socketInput = candidate.getInputStream()
                // Socket.soTimeout only covers reads. Okio closes the socket if a write stalls,
                // even if a full input queue prevents the RPC collector from seeing peer EOF.
                socketOutput = candidate.sink().apply {
                    timeout().timeout(writeTimeoutMillis, TimeUnit.MILLISECONDS)
                }.buffer().outputStream()
            }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun outputFlow(): Flow<Nezha.IOStreamData> = flow {
        for (data in outputChannel) { emit(data) }
    }

    fun close() {
        if (closed.getAndSet(true)) return
        Logger.i("NatManager: 正在关闭 NAT 会话")
        inputChannel.close()
        try { socket?.close() } catch (_: Exception) {}
        // Socket.close() interrupts its writer. Never flush the writer-owned buffer here.
        try { socketInput?.close() } catch (_: Exception) {}
        outputChannel.close()
        socket = null
        socketInput = null
        socketOutput = null
    }

    private suspend fun readLocalLoop(): Boolean = withContext(Dispatchers.IO) {
        val buffer = ByteArray(10240)
        try {
            while (!closed.get()) {
                val bytesRead = socketInput?.read(buffer) ?: return@withContext false
                if (bytesRead == -1) return@withContext !closed.get()
                if (bytesRead > 0) {
                    sendToStream(ByteString.copyFrom(buffer, 0, bytesRead))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!closed.get()) {
                Logger.e("NatManager: 读取本地 Socket 数据异常 (Error=${e.javaClass.simpleName})")
            }
        }
        false
    }

    private suspend fun keepAliveLoop() {
        try {
            while (!closed.get()) {
                delay(30_000)
                if (closed.get()) break
                sendToStream(ByteString.EMPTY)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    private suspend fun sendToStream(byteString: ByteString) {
        if (closed.get()) return
        try {
            outputChannel.send(
                Nezha.IOStreamData.newBuilder()
                    .setData(byteString)
                    .build()
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    private suspend fun writeLocalLoop() {
        try {
            for (data in inputChannel) {
                val output = socketOutput ?: break
                output.write(data)
                output.flush()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!closed.get()) {
                Logger.e("NatManager: 写入本地 Socket 失败 (Error=${e.javaClass.simpleName})")
            }
        }
    }

    private fun parseHostPort(hostPort: String): Pair<String, Int> =
        requireValidNatTarget(hostPort).let { result ->
            result.host to result.port
        }
}
