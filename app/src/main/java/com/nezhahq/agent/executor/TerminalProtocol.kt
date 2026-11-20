package com.nezhahq.agent.executor

import com.nezhahq.agent.util.shellEscape
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

internal data class TerminalIdentity(val pid: Int, val group: Int, val session: Int, val started: Long, val uid: Int) {
    init {
        require(pid > 1 && group == pid && session == pid && started > 0 && uid >= 0)
    }
}

internal sealed interface TerminalOutput {
    data class Bytes(val value: ByteArray) : TerminalOutput
    data class Ready(val identity: TerminalIdentity) : TerminalOutput
    data class Complete(val commandId: Long, val exit: Int) : TerminalOutput
}

internal class TerminalProtocol(token: String = UUID.randomUUID().toString().replace("-", "")) {
    init { require(token.length in 16..64 && token.all { it.isLetterOrDigit() && it.code < 128 }) }
    private val prefix = "\u001eNEZHA_${token}:".toByteArray(Charsets.US_ASCII)
    private val pending = ArrayList<Byte>()
    private var record = false
    private val variable = "_nz_$token"

    fun bootstrap(): String = """
        {
        exec 8>&1 4<&0
        ${variable}_status=0
        ${variable}_busy=0
        trap 'if [ "${'$'}${variable}_busy" = 1 ]; then ${variable}_busy=0; return 130; fi' INT
        ${variable}_identity() {
            IFS= read -r ${variable}_stat < /proc/${'$'}${'$'}/stat || exit 1
            ${variable}_stat=${'$'}{${variable}_stat##*) }
            set -- ${'$'}${variable}_stat
            ${variable}_uid=
            while read -r ${variable}_key ${variable}_real ${variable}_effective ${variable}_rest; do
                if [ "${'$'}${variable}_key" = Uid: ]; then
                    [ "${'$'}${variable}_real" = "${'$'}${variable}_effective" ] || exit 1
                    ${variable}_uid=${'$'}${variable}_real
                    break
                fi
            done < /proc/self/status
            [ -n "${'$'}${variable}_uid" ] || exit 1
            printf '${prefix.toString(Charsets.US_ASCII)}READY:%s:%s:%s:%s:%s\037\n' "${'$'}${'$'}" "${'$'}3" "${'$'}4" "${'$'}{20}" "${'$'}${variable}_uid" >&8
        }
        ${variable}_identity
        while IFS= read -r ${variable}_id <&4; do
            case "${'$'}${variable}_id" in ''|*[!0-9]*) exit 1;; esac
            . /proc/self/fd/4 </dev/null
            ${variable}_status=${'$'}?
            ${variable}_busy=0
            printf '${prefix.toString(Charsets.US_ASCII)}DONE:%s:%d\037\n' "${'$'}${variable}_id" "${'$'}${variable}_status" >&8
        done
        }
    """.trimIndent()

    fun command(id: Long, text: String): String {
        require(id > 0)
        return """
            $id
            {
            ${variable}_busy=1
            ${variable}_command=${shellEscape(text)}
            if (exit "${'$'}${variable}_status"); then
                eval "${'$'}${variable}_command" </dev/null
            else
                eval "${'$'}${variable}_command" </dev/null
            fi
            ${variable}_status=${'$'}?
            ${variable}_busy=0
            return "${'$'}${variable}_status"
            }

        """.trimIndent()
    }

    fun accept(bytes: ByteArray, count: Int = bytes.size): List<TerminalOutput> {
        val events = mutableListOf<TerminalOutput>()
        val output = ByteArrayOutputStream(count)
        fun flush() {
            if (output.size() > 0) {
                events += TerminalOutput.Bytes(output.toByteArray())
                output.reset()
            }
        }
        for (index in 0 until count) {
            val byte = bytes[index]
            if (record) {
                if (byte == 31.toByte()) {
                    flush()
                    events += decode(pending.toByteArray().toString(Charsets.US_ASCII))
                    pending.clear()
                    record = false
                    skipNewline = true
                } else {
                    if (pending.size >= 128) throw IOException("Terminal marker exceeds its limit")
                    pending += byte
                }
                continue
            }
            if (skipNewline) {
                skipNewline = false
                if (byte == 10.toByte()) continue
            }
            pending += byte
            while (pending.isNotEmpty() && pending.indices.any { pending[it] != prefix[it] }) {
                output.write(pending.removeAt(0).toInt())
            }
            if (pending.size == prefix.size) {
                pending.clear()
                record = true
            }
        }
        flush()
        return events
    }

    private var skipNewline = false

    private fun decode(value: String): TerminalOutput {
        val fields = value.split(':')
        try {
            return when {
                fields.size == 6 && fields[0] == "READY" -> TerminalOutput.Ready(TerminalIdentity(
                    fields[1].toInt(), fields[2].toInt(), fields[3].toInt(), fields[4].toLong(), fields[5].toInt()
                ))
                fields.size == 3 && fields[0] == "DONE" -> {
                    val id = fields[1].toLong()
                    val exit = fields[2].toInt()
                    require(id > 0 && exit in 0..255)
                    TerminalOutput.Complete(id, exit)
                }
                else -> throw IOException("Invalid terminal marker")
            }
        } catch (failure: IllegalArgumentException) {
            throw IOException("Invalid terminal identity or result", failure)
        }
    }
}

internal fun terminalSignalScript(identity: TerminalIdentity, signal: String, apk: String): String {
    require(signal == "INT" || signal == "KILL")
    return "CLASSPATH=${shellEscape(apk)} /system/bin/app_process /system/bin " +
        "com.nezhahq.agent.executor.LegacyProcessMain signal ${identity.uid} ${identity.pid} ${identity.started} $signal"
}
