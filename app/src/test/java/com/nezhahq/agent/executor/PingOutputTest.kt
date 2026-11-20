package com.nezhahq.agent.executor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PingOutputTest {
    @Test
    fun `the reply line of toybox and iputils ping is parsed`() {
        val output = """
            PING 1.1.1.1 (1.1.1.1) 56(84) bytes of data.
            64 bytes from 1.1.1.1: icmp_seq=1 ttl=57 time=12.3 ms

            --- 1.1.1.1 ping statistics ---
            1 packets transmitted, 1 received, 0% packet loss, time 0ms
            rtt min/avg/max/mdev = 12.345/12.345/12.345/0.000 ms
        """.trimIndent()

        assertEquals(12.3f, parsePingRoundTripMillis(output))
    }

    @Test
    fun `whole-millisecond and sub-millisecond replies are parsed`() {
        assertEquals(7f, parsePingRoundTripMillis("64 bytes from ::1: icmp_seq=1 ttl=64 time=7 ms"))
        assertEquals(0.045f, parsePingRoundTripMillis("64 bytes from 127.0.0.1: icmp_seq=1 ttl=64 time=0.045 ms"))
        assertEquals(1f, parsePingRoundTripMillis("64 bytes from 10.0.0.1: icmp_seq=1 ttl=64 time<1 ms"))
    }

    @Test
    fun `the statistics line is not mistaken for a reply`() {
        val output = """
            PING 10.255.255.1 (10.255.255.1) 56(84) bytes of data.

            --- 10.255.255.1 ping statistics ---
            1 packets transmitted, 0 received, 100% packet loss, time 0ms
        """.trimIndent()

        assertNull(parsePingRoundTripMillis(output))
    }

    @Test
    fun `empty or unrelated output yields no reading`() {
        assertNull(parsePingRoundTripMillis(""))
        assertNull(parsePingRoundTripMillis("ping: unknown host example.invalid"))
    }
}
