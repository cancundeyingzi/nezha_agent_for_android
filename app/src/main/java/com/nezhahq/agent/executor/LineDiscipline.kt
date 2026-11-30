package com.nezhahq.agent.executor

internal sealed interface LineDisciplineEffect {
    data class Echo(val text: String) : LineDisciplineEffect
    data class SendToShell(val text: String) : LineDisciplineEffect
    data class RunAgentCommand(val subcommand: String) : LineDisciplineEffect
    data object AwaitPrompt : LineDisciplineEffect
    data object SendInterrupt : LineDisciplineEffect
    data object Interrupt : LineDisciplineEffect
}

internal class LineDiscipline(private val prompt: String, private val maxCommandLength: Int) {
    private enum class InputState { NORMAL, ESC, CSI }
    private val line = StringBuilder()
    private var state = InputState.NORMAL
    private var overflow = false
    private var invalidUtf8 = false
    private var remainingUtf8 = 0
    private var codePoint = 0
    private var minimumCodePoint = 0
    private var characters = 0
    val currentLine: String get() = line.toString()

    fun onByte(byte: Byte): List<LineDisciplineEffect> {
        val value = byte.toInt() and 255
        if (remainingUtf8 > 0) {
            if (value in 128..191) {
                codePoint = (codePoint shl 6) or (value and 63)
                remainingUtf8--
                if (remainingUtf8 > 0) return emptyList()
                if (codePoint < minimumCodePoint || codePoint > 0x10FFFF || codePoint in 0xD800..0xDFFF) {
                    invalidUtf8 = true
                    return emptyList()
                }
                return appendCodePoint(codePoint)
            }
            remainingUtf8 = 0
            invalidUtf8 = true
        }
        return when (state) {
            InputState.ESC -> {
                state = if (value == 91) InputState.CSI else InputState.NORMAL
                emptyList()
            }
            InputState.CSI -> {
                if (value in 64..126) state = InputState.NORMAL
                emptyList()
            }
            InputState.NORMAL -> normal(value)
        }
    }

    fun resolveInterrupt(awaitingPrompt: Boolean): LineDisciplineEffect =
        if (awaitingPrompt) LineDisciplineEffect.SendInterrupt else echo(prompt)

    private fun normal(value: Int): List<LineDisciplineEffect> = when (value) {
        27 -> { state = InputState.ESC; emptyList() }
        13 -> enter()
        10 -> emptyList()
        9 -> appendCodePoint(32)
        8, 127 -> eraseLast()
        3 -> {
            clear()
            listOf(echo("^C\r\n"), LineDisciplineEffect.Interrupt)
        }
        21 -> {
            var width = 0
            var offset = 0
            while (offset < line.length) {
                val point = Character.codePointAt(line, offset)
                width += terminalWidth(point)
                offset += Character.charCount(point)
            }
            clear()
            if (width == 0) emptyList() else listOf(echo("\b \b".repeat(width)))
        }
        4 -> if (line.isEmpty()) listOf(echo("\r\n[使用 exit 命令退出]\r\n"), echo(prompt)) else emptyList()
        in 32..126 -> appendCodePoint(value)
        in 194..223 -> beginUtf8(value and 31, 1, 128)
        in 224..239 -> beginUtf8(value and 15, 2, 2048)
        in 240..244 -> beginUtf8(value and 7, 3, 65536)
        in 128..255 -> { invalidUtf8 = true; emptyList() }
        else -> emptyList()
    }

    private fun beginUtf8(initial: Int, remaining: Int, minimum: Int): List<LineDisciplineEffect> {
        codePoint = initial
        remainingUtf8 = remaining
        minimumCodePoint = minimum
        return emptyList()
    }

    private fun appendCodePoint(value: Int): List<LineDisciplineEffect> {
        if (characters >= maxCommandLength) { overflow = true; return emptyList() }
        if (Character.isISOControl(value)) { invalidUtf8 = true; return emptyList() }
        val text = String(Character.toChars(value))
        line.append(text)
        characters++
        return listOf(echo(text))
    }

    private fun eraseLast(): List<LineDisciplineEffect> {
        if (line.isEmpty()) return emptyList()
        val last = Character.codePointBefore(line, line.length)
        line.delete(line.length - Character.charCount(last), line.length)
        characters--
        return listOf(echo("\b \b".repeat(terminalWidth(last))))
    }

    private fun enter(): List<LineDisciplineEffect> {
        if (overflow || invalidUtf8) {
            val message = if (invalidUtf8) "[Command rejected: invalid UTF-8 input]"
                else "[Command rejected: maximum length is $maxCommandLength characters]"
            clear()
            return listOf(echo("\r\n"), echo("$message\r\n"), echo(prompt))
        }
        val command = line.toString().trim()
        clear()
        return when {
            command == "@agent" || command.startsWith("@agent ") -> listOf(
                echo("\r\n"), LineDisciplineEffect.RunAgentCommand(command.removePrefix("@agent").trim()), echo(prompt)
            )
            command.isNotEmpty() -> listOf(echo("\r\n"), LineDisciplineEffect.AwaitPrompt,
                LineDisciplineEffect.SendToShell("$command\n"))
            else -> listOf(echo("\r\n"), echo(prompt))
        }
    }

    private fun clear() {
        line.clear()
        characters = 0
        overflow = false
        invalidUtf8 = false
        remainingUtf8 = 0
    }

    private fun echo(text: String) = LineDisciplineEffect.Echo(text)
}

private fun terminalWidth(codePoint: Int): Int {
    val kind = Character.getType(codePoint)
    if (kind == Character.NON_SPACING_MARK.toInt() || kind == Character.ENCLOSING_MARK.toInt() ||
        kind == Character.FORMAT.toInt()) return 0
    return if (codePoint in 0x1100..0x115F || codePoint in 0x2E80..0xA4CF ||
        codePoint in 0xAC00..0xD7A3 || codePoint in 0xF900..0xFAFF || codePoint in 0xFE10..0xFE6F ||
        codePoint in 0xFF01..0xFF60 || codePoint in 0xFFE0..0xFFE6 || codePoint in 0x1F300..0x1FAFF ||
        codePoint in 0x20000..0x3FFFD) 2 else 1
}

internal class TerminalNewlines {
    private var carriageReturn = false
    fun translate(data: ByteArray, length: Int): ByteArray {
        val result = ByteArray(length * 2)
        var written = 0
        for (index in 0 until length) {
            val value = data[index]
            if (value == 10.toByte() && !carriageReturn) result[written++] = 13
            result[written++] = value
            carriageReturn = value == 13.toByte()
        }
        return result.copyOf(written)
    }
}

internal fun translateLfToCrlf(data: ByteArray, length: Int): ByteArray = TerminalNewlines().translate(data, length)
