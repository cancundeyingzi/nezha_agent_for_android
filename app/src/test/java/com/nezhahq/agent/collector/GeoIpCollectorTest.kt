package com.nezhahq.agent.collector

import com.nezhahq.agent.LoopbackHttpServer
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GeoIpCollectorTest {

    @Test
    fun acceptsExactly64KiBWithFixedOrUnknownLength() {
        val trace = "ip=192.0.2.1\nloc=US\npadding=".padEnd(64 * 1024, 'x').toByteArray()
        for (chunked in listOf(false, true)) {
            assertEquals(
                GeoIpCollector.FetchResult("192.0.2.1", "US"),
                lookup({ respond(trace, chunked) })
            )
        }
    }

    @Test
    fun retriesOversizedFixedLengthChunkedAndGzipResponses() {
        val trace = "ip=192.0.2.1\npadding=".padEnd(64 * 1024 + 1, 'x').toByteArray()
        val compressed = gzip(trace)
        val oversized = listOf<Socket.() -> Unit>(
            { respond(trace) },
            { respond(trace, chunked = true) },
            { respond(compressed, gzipEncoded = true) }
        )
        for (respondOversized in oversized) {
            assertEquals(
                GeoIpCollector.FetchResult("192.0.2.2", null),
                lookup(respondOversized, { respond("192.0.2.2\n".toByteArray()) })
            )
        }
    }

    @Test
    fun retriesAfterTruncatedGzipAndReadsValidCompressedTrace() {
        val compressed = gzip("ip=192.0.2.2\nloc=JP\n".toByteArray())
        val first = gzip("192.0.2.1\n".toByteArray())
        val result = lookup(
            { respond(first.copyOf(first.size - 8), gzipEncoded = true) },
            { respond(compressed, gzipEncoded = true) }
        )
        assertEquals(GeoIpCollector.FetchResult("192.0.2.2", "JP"), result)
    }

    @Test
    fun cancellationDuringBodyReadCancelsCallAndSkipsFallback() {
        val reading = CompletableDeferred<Call>()
        val idle = CompletableDeferred<Unit>()
        val startedCalls = AtomicInteger()
        val peerClosed = CompletableDeferred<Unit>()
        val client = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callStart(call: Call) {
                startedCalls.incrementAndGet()
            }

            override fun responseBodyStart(call: Call) {
                reading.complete(call)
            }
        }).build()
        client.dispatcher.idleCallback = Runnable { idle.complete(Unit) }

        val partialTrace: Socket.() -> Unit = {
            getOutputStream().write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nip=192.0.2.1\n".toByteArray())
            try {
                assertEquals(-1, getInputStream().read())
            } catch (_: SocketException) {
                // A connection reset also confirms that the client closed its socket.
            }
            peerClosed.complete(Unit)
        }
        withEndpoints(client, partialTrace, { respond("192.0.2.2\n".toByteArray()) }) { endpoints ->
            val running = launch {
                GeoIpCollector.fetchIp(GeoIpCollector.IpFamily.V4, client, endpoints)
                fail("Cancelled lookup returned normally")
            }
            val call = reading.await()
            running.cancelAndJoin()
            peerClosed.await()
            idle.await()
            assertTrue(call.isCanceled())
            assertEquals(1, startedCalls.get())
        }
    }

    private fun lookup(vararg responses: Socket.() -> Unit): GeoIpCollector.FetchResult? {
        val client = OkHttpClient()
        return withEndpoints(client, *responses) { endpoints ->
            GeoIpCollector.fetchIp(GeoIpCollector.IpFamily.V4, client, endpoints)
        }
    }

    private fun <T> withEndpoints(
        client: OkHttpClient,
        vararg responses: Socket.() -> Unit,
        block: suspend CoroutineScope.(List<String>) -> T
    ): T {
        val servers = responses.map { LoopbackHttpServer(it) }
        return try {
            runBlocking { withTimeout(5_000) { block(servers.map { it.url }) } }
        } finally {
            servers.forEach { it.close() }
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }

    private fun Socket.respond(bytes: ByteArray, chunked: Boolean = false, gzipEncoded: Boolean = false) {
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\nConnection: close\r\n")
            if (gzipEncoded) append("Content-Encoding: gzip\r\n")
            if (chunked) append("Transfer-Encoding: chunked\r\n\r\n${bytes.size.toString(16)}\r\n")
            else append("Content-Length: ${bytes.size}\r\n\r\n")
        }
        val output = getOutputStream()
        output.write(headers.toByteArray())
        output.write(bytes)
        if (chunked) output.write("\r\n0\r\n\r\n".toByteArray())
    }

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(bytes) }
    }.toByteArray()

    @Test
    fun parseTraceBodyReadsIpAndCountryCode() {
        val trace = GeoIpCollector.parseTraceBody(
            """
            fl=114f114
            h=blog.cloudflare.com
            ip=1.2.3.4
            loc=US
            uag=Mozilla/5.0
            """.trimIndent()
        )

        assertEquals("1.2.3.4", trace.ip)
        assertEquals("US", trace.countryCode)
    }

    @Test
    fun parseTraceBodyReadsIpv6() {
        val trace = GeoIpCollector.parseTraceBody(
            """
            ip=2001:db8::1
            loc=JP
            """.trimIndent()
        )

        assertEquals("2001:db8::1", trace.ip)
        assertEquals("JP", trace.countryCode)
    }

    @Test
    fun parseTraceBodyAcceptsPlainIpResponse() {
        val trace = GeoIpCollector.parseTraceBody("8.8.8.8\n")

        assertEquals("8.8.8.8", trace.ip)
        assertNull(trace.countryCode)
    }

    @Test
    fun parseTraceBodyReturnsNullIpWhenMissing() {
        val trace = GeoIpCollector.parseTraceBody(
            """
            fl=114f114
            loc=CN
            """.trimIndent()
        )

        assertNull(trace.ip)
        assertEquals("CN", trace.countryCode)
    }

    @Test
    fun validateIpForFamilyAcceptsOnlyRequestedFamily() {
        assertEquals(
            "1.2.3.4",
            GeoIpCollector.validateIpForFamily("1.2.3.4", GeoIpCollector.IpFamily.V4)
        )
        assertNull(
            GeoIpCollector.validateIpForFamily("2001:db8::1", GeoIpCollector.IpFamily.V4)
        )

        assertEquals(
            "2001:db8:0:0:0:0:0:1",
            GeoIpCollector.validateIpForFamily("2001:db8::1", GeoIpCollector.IpFamily.V6)
        )
        assertNull(
            GeoIpCollector.validateIpForFamily("1.2.3.4", GeoIpCollector.IpFamily.V6)
        )
    }

    @Test
    fun validateIpForFamilyRejectsInvalidAddresses() {
        assertNull(
            GeoIpCollector.validateIpForFamily("999.2.3.4", GeoIpCollector.IpFamily.V4)
        )
        assertNull(
            GeoIpCollector.validateIpForFamily("not-an-ip", GeoIpCollector.IpFamily.V6)
        )
    }
}
