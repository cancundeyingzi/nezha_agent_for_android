package com.nezhahq.agent.executor

import org.junit.Assert.*
import org.junit.Test

class TerminalUtf8Test {
    @Test fun splitUtf8BytesProduceTheOriginalCommand() {
        val line = LineDiscipline("$ ", 8192)
        val text = "cat '/sdcard/中文😀.txt'"
        text.toByteArray().forEach { line.onByte(it) }
        assertEquals(text, line.currentLine)
        assertTrue(line.onByte(13).contains(LineDisciplineEffect.SendToShell("$text\n")))
    }

    @Test fun backspaceErasesOneCodePointAndItsDisplayColumns() {
        val line = LineDiscipline("$ ", 8192)
        "a中😀".toByteArray().forEach { line.onByte(it) }
        assertEquals(listOf(LineDisciplineEffect.Echo("\b \b\b \b")), line.onByte(127))
        assertEquals("a中", line.currentLine)
        assertEquals(listOf(LineDisciplineEffect.Echo("\b \b\b \b")), line.onByte(8))
        assertEquals("a", line.currentLine)
    }

    @Test fun tabBecomesASpaceAndInvalidUtf8RejectsTheWholeCommand() {
        val line = LineDiscipline("$ ", 8192)
        "echo\tok".toByteArray().forEach { line.onByte(it) }
        assertEquals("echo ok", line.currentLine)
        assertTrue(line.onByte(13).contains(LineDisciplineEffect.SendToShell("echo ok\n")))
        byteArrayOf(0xC0.toByte(), 0xAF.toByte()).forEach { line.onByte(it) }
        val rejected = line.onByte(13)
        assertTrue(rejected.none { it is LineDisciplineEffect.SendToShell })
        assertTrue(rejected.any { it is LineDisciplineEffect.Echo && "invalid UTF-8" in it.text })
        "ok".toByteArray().forEach { line.onByte(it) }
        assertEquals("ok", line.currentLine)
    }

    @Test fun carriageReturnAcrossOutputChunksIsNotDuplicated() {
        val translator = TerminalNewlines()
        val first = translator.translate("one\r".toByteArray(), 4)
        val second = translator.translate("\ntwo\n".toByteArray(), 5)
        assertEquals("one\r\ntwo\r\n", (first + second).toString(Charsets.UTF_8))
    }
}
