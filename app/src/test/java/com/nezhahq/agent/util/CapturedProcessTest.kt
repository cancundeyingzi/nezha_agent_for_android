package com.nezhahq.agent.util

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class CapturedProcessTest {
    @Test fun processStreamsAreCapturedExactlyOnce() {
        val getters = IntArray(3)
        val raw = object : Process() {
            override fun getOutputStream(): ByteArrayOutputStream { getters[0]++; return ByteArrayOutputStream() }
            override fun getInputStream(): ByteArrayInputStream { getters[1]++; return ByteArrayInputStream(ByteArray(0)) }
            override fun getErrorStream(): ByteArrayInputStream { getters[2]++; return ByteArrayInputStream(ByteArray(0)) }
            override fun waitFor() = 0
            override fun exitValue() = 0
            override fun destroy() = Unit
        }
        val captured = CapturedProcess.capture(raw)
        assertSame(captured, CapturedProcess.capture(captured))
        repeat(20) {
            captured.outputStream.write(0)
            captured.inputStream.read()
            captured.errorStream.read()
        }
        captured.closeStreams()
        captured.closeStreams()
        assertEquals(listOf(1, 1, 1), getters.toList())
    }

    @Test fun partialCaptureClosesOnlyAcquiredStreamsAndDestroysTheProcess() {
        var destroyed = false
        var stdinClosed = false
        var stdoutClosed = false
        var errorGets = 0
        val raw = object : Process() {
            override fun getOutputStream() = object : ByteArrayOutputStream() {
                override fun close() { stdinClosed = true }
            }
            override fun getInputStream() = object : ByteArrayInputStream(ByteArray(0)) {
                override fun close() { stdoutClosed = true }
            }
            override fun getErrorStream(): ByteArrayInputStream { errorGets++; throw IOException("relay failed") }
            override fun waitFor() = 0
            override fun exitValue() = 0
            override fun destroy() { destroyed = true }
        }
        assertThrows(IOException::class.java) { CapturedProcess.capture(raw) }
        assertTrue(destroyed)
        assertTrue(stdinClosed)
        assertTrue(stdoutClosed)
        assertEquals(1, errorGets)
    }
}
