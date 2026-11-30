package com.nezhahq.agent.executor

import android.system.Os
import com.nezhahq.agent.mcp.helper.AndroidHelperIsolation
import com.nezhahq.agent.mcp.transport.AndroidApplicationProcessControl
import com.nezhahq.agent.mcp.transport.ApplicationHelperLease
import com.nezhahq.agent.mcp.transport.ApplicationProcessIdentity
import com.nezhahq.agent.mcp.transport.HelperProcessCleanup
import com.nezhahq.agent.mcp.transport.HelperProtocol
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.IOException
import kotlin.concurrent.thread

internal interface CommandProcess {
    fun openOutput(): InputStream
    fun exitValue(): Int
    fun terminate()
    fun close()
}

// Independent of Task15's helper budget. Reserve a slot before starting the native child.
private val commandCleanup = HelperProcessCleanup()
private const val COMMAND_GO = 1

private fun commandGroupExited(identity: ApplicationProcessIdentity): Boolean {
    val pid = identity.stat.pid
    if (!processGroupExists(pid)) return true
    // A new leader with the same numeric PID can exist only after the original group is gone.
    val current = runCatching { AndroidApplicationProcessControl.identity(pid) }.getOrNull()
    return current != null && current.stat.startTimeTicks != identity.stat.startTimeTicks
}

internal fun startLegacyCommand(apk: String, command: String): CommandProcess {
    val nonce = HelperProtocol.nonce()
    val uid = Os.getuid()
    val lease = ApplicationHelperLease.start(uid, AndroidApplicationProcessControl, cleanup = commandCleanup,
        groupExited = ::commandGroupExited) {
        val launch = "exec /system/bin/app_process /system/bin com.nezhahq.agent.executor.LegacyProcessMain " +
            "command \"\$1\" \"\$2\" 2>/dev/null"
        ProcessBuilder("/system/bin/sh", "-c", launch, "sh", HelperProtocol.nonceArgument(nonce), command)
            .apply { environment()["CLASSPATH"] = apk }.start()
    }
    return object : CommandProcess {
        private var commandExit: Int? = null

        override fun openOutput(): InputStream {
            val output = DataInputStream(lease.stdout)
            val bytes = ByteArray(HelperProtocol.HELLO_BYTES)
            try {
                output.readFully(bytes)
            } catch (failure: EOFException) {
                throw IOException("Command helper exited before confirming its session", failure)
            }
            val hello = HelperProtocol.decodeHello(bytes)
            check(hello.verified(nonce, uid) && hello.startTimeTicks > 0) { "Invalid command session identity" }
            lease.acceptIdentity(hello)
            lease.stdin.write(COMMAND_GO)
            lease.stdin.flush()
            return CommandOutput(output) { commandExit = it }
        }

        override fun exitValue(): Int {
            val code = commandExit ?: throw IOException("Command helper exited without a shell status")
            lease.close()
            if (!lease.pollCleanup()) throw IllegalThreadStateException("Command group has not exited")
            return code
        }
        override fun terminate() = lease.close()
        override fun close() = lease.close()
    }
}

/** Positive lengths carry raw output; zero followed by one unsigned byte is the shell exit status. */
private class CommandOutput(private val input: DataInputStream, private val onExit: (Int) -> Unit) : InputStream() {
    private var remaining = 0
    private var finished = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (finished) return -1
        if (remaining == 0) {
            remaining = input.readInt()
            if (remaining == 0) {
                onExit(input.readUnsignedByte())
                finished = true
                return -1
            }
            if (remaining !in 1..HelperProtocol.OUTPUT_CHUNK_BYTES) throw IOException("Invalid command output length")
        }
        val count = input.read(bytes, offset, minOf(length, remaining))
        if (count < 0) throw EOFException("Incomplete command output")
        remaining -= count
        return count
    }
}

/** The leader stays verifiable through normal completion, even after descendants close their output. */
internal fun runLegacyCommandChild(nonceArgument: String, command: String) {
    val nonce = requireNotNull(HelperProtocol.parseNonce(nonceArgument))
    val isolation = AndroidHelperIsolation()
    val input = FileInputStream(FileDescriptor.`in`)
    val output = DataOutputStream(FileOutputStream(FileDescriptor.out))
    val hello = isolation.establish(nonce)
    output.write(HelperProtocol.encodeHello(hello))
    output.flush()
    check(input.read() == COMMAND_GO)
    val owner = thread(name = "task4-owner", isDaemon = true) {
        try { input.read() } finally { isolation.terminate() }
    }
    try {
        // fd3 carries the exit code around the pipeline. The original sh -c only sees its usual
        // descriptors. cat keeps the native wrapper alive if a grandchild retains stdout.
        // The wrapper's stderr carries user output. Its stdout is reserved for the exit code.
        val wrapper = ProcessBuilder("sh", "-c",
            """exec 3>&1; { sh -c "$1" 3>&- 2>&1; printf '%d' "$?" >&3; } | /system/bin/cat >&2""",
            "sh", command).apply { environment().remove("CLASSPATH") }.start()
        wrapper.outputStream.close() // Task4 has no input channel.
        wrapper.errorStream.use { merged ->
            val buffer = ByteArray(HelperProtocol.OUTPUT_CHUNK_BYTES)
            while (true) {
                val read = merged.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                output.writeInt(read)
                output.write(buffer, 0, read)
            }
        }
        check(wrapper.waitFor() == 0) { "Command output could not be collected" }
        val code = wrapper.inputStream.bufferedReader().use { it.readText().toInt() }
        check(code in 0..255)
        output.writeInt(0)
        output.writeByte(code)
        output.flush()
        owner.join()
    } finally {
        isolation.terminate()
    }
}
