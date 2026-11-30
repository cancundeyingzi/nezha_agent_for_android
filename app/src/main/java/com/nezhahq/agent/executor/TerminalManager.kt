package com.nezhahq.agent.executor

import android.content.Context
import com.google.protobuf.ByteString
import com.nezhahq.agent.util.Logger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import proto.Nezha.IOStreamData
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub

class TerminalManager internal constructor(
    private val streamId: String,
    private val openIoStream: (Flow<IOStreamData>) -> Flow<IOStreamData>,
    private val openShell: suspend () -> TerminalShell,
    private val agentCommand: suspend (String) -> String
) {
    internal constructor(context: Context, stub: NezhaServiceCoroutineStub, streamId: String, owner: TerminalSessionOwner) : this(
        streamId, { stub.iOStream(it) }, { owner.open { openAndroidTerminal(context) } }, AgentCommandHandler(context)::execute
    )

    private val commands = Channel<String>(8)
    private val outgoing = Channel<IOStreamData>(16)
    private val closed = AtomicBoolean()
    private val discipline = LineDiscipline(PROMPT, 8 * 1024)

    suspend fun run() {
        try {
            coroutineScope session@{
                var shell: TerminalShell? = null
                try {
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable + Dispatchers.IO) { shell = openShell() }
                    currentCoroutineContext().ensureActive()
                    val backend = checkNotNull(shell)
                    outgoing.send(frame(STREAM_MAGIC + streamId.toByteArray(Charsets.UTF_8)))
                    sendOutput("\r\n========== Nezha Agent Terminal ==========\r\n")
                    sendOutput("  模式: ${backend.type} | 输入 @agent help 查看虚拟指令\r\n")
                    sendOutput("  按行执行；Ctrl+C 中断当前命令；不支持需要 PTY 的交互程序\r\n")
                    sendOutput("==========================================\r\n\r\n")
                    launch(Dispatchers.IO) {
                        val newlines = TerminalNewlines()
                        try {
                            backend.run { sendOutput(newlines.translate(it, it.size)) }
                        } finally {
                            this@session.cancel()
                        }
                    }
                    launch(Dispatchers.IO) {
                        backend.execute(":")
                        sendOutput(PROMPT)
                        for (command in commands) {
                            backend.execute(command)
                            sendOutput(PROMPT)
                        }
                    }
                    launch {
                        while (isActive) {
                            delay(30_000)
                            outgoing.send(frame(ByteArray(0)))
                        }
                    }
                    openIoStream(outputFlow()).collect { data ->
                        val bytes = data.data.toByteArray()
                        if (bytes.isNotEmpty() && bytes[0] == 0.toByte()) {
                            for (index in 1 until bytes.size) {
                                for (effect in discipline.onByte(bytes[index])) apply(effect, backend)
                            }
                        }
                    }
                    this@session.cancel()
                } finally {
                    closed.set(true)
                    commands.close()
                    try {
                        withContext(NonCancellable) { shell?.close() }
                    } finally {
                        outgoing.close()
                    }
                }
            }
        } catch (cancellation: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancellation
        } catch (failure: Exception) {
            Logger.i("TerminalManager: 终端会话结束 (Error=${failure.javaClass.simpleName})")
        }
    }

    private suspend fun apply(effect: LineDisciplineEffect, shell: TerminalShell) {
        when (effect) {
            is LineDisciplineEffect.Echo -> sendOutput(effect.text)
            is LineDisciplineEffect.SendToShell -> {
                if (!commands.trySend(effect.text.removeSuffix("\n")).isSuccess) {
                    sendOutput("命令队列已满，请等待当前命令结束\r\n")
                }
            }
            is LineDisciplineEffect.RunAgentCommand -> {
                try {
                    sendOutput(agentCommand(effect.subcommand))
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Exception) {
                    Logger.e("TerminalManager: 虚拟指令失败 (Error=${failure.javaClass.simpleName})")
                    sendOutput("指令执行失败\r\n")
                }
            }
            LineDisciplineEffect.AwaitPrompt -> Unit
            LineDisciplineEffect.Interrupt, LineDisciplineEffect.SendInterrupt ->
                if (!shell.interrupt()) sendOutput(PROMPT)
        }
    }

    private fun outputFlow(): Flow<IOStreamData> = flow { for (data in outgoing) emit(data) }
    private suspend fun sendOutput(text: String) = sendOutput(text.toByteArray(Charsets.UTF_8))
    private suspend fun sendOutput(bytes: ByteArray) {
        if (!closed.get()) outgoing.send(frame(bytes))
    }
    private fun frame(bytes: ByteArray) = IOStreamData.newBuilder().setData(ByteString.copyFrom(bytes)).build()

    private companion object {
        const val PROMPT = "nezha:/ $ "
        val STREAM_MAGIC = byteArrayOf(0xFF.toByte(), 0x05, 0xFF.toByte(), 0x05)
    }
}
