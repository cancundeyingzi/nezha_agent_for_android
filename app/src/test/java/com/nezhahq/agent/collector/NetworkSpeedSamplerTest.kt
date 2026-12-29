package com.nezhahq.agent.collector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkSpeedSamplerTest {
    @Test
    fun `normal samples calculate bytes per second`() {
        val sampler = NetworkSpeedSampler()
        sampler.sample(reading(1_000L, 2_000L), 1_000L)

        val sample = sampler.sample(reading(4_000L, 8_000L), 3_000L)

        assertEquals(1_500L, sample.rxBytesPerSecond)
        assertEquals(3_000L, sample.txBytesPerSecond)
    }

    @Test
    fun `counter rollback cannot become an unsigned dashboard spike`() {
        val sampler = NetworkSpeedSampler()
        sampler.sample(reading(10_000L, 20_000L), 1_000L)

        val sample = sampler.sample(reading(500L, 700L), 3_000L)

        assertEquals(0L, sample.rxBytesPerSecond)
        assertEquals(0L, sample.txBytesPerSecond)
    }

    @Test
    fun `total counter rollback preserves the other direction`() {
        val sampler = NetworkSpeedSampler()
        sampler.sample(reading(100L, 200L, TrafficSource.TOTAL_TRAFFIC_STATS), 0L)

        val rxReset = sampler.sample(reading(5L, 220L, TrafficSource.TOTAL_TRAFFIC_STATS), 1_000L)
        val txReset = sampler.sample(reading(15L, 8L, TrafficSource.TOTAL_TRAFFIC_STATS), 2_000L)

        assertEquals(NetworkSample(TrafficSnapshot(100L, 220L), 0L, 20L), rxReset)
        assertEquals(NetworkSample(TrafficSnapshot(110L, 220L), 10L, 0L), txReset)
    }

    @Test
    fun `recovering network stats bucket does not replay historical traffic`() {
        val sampler = NetworkSpeedSampler()
        fun sample(atMs: Long, wifi: TrafficSnapshot, mobile: TrafficSnapshot?): NetworkSample {
            val counters = networkStatsCounters(intArrayOf(1, 0)) { if (it == 1) wifi else mobile }
            return sampler.sample(TrafficReading(checkNotNull(counters), TrafficSource.NETWORK_STATS), atMs)
        }

        sample(0L, TrafficSnapshot(100L, 200L), TrafficSnapshot(10_000L, 20_000L))
        val missing = sample(1_000L, TrafficSnapshot(120L, 240L), null)
        val restored = sample(2_000L, TrafficSnapshot(140L, 280L), TrafficSnapshot(10_300L, 20_500L))
        val next = sample(3_000L, TrafficSnapshot(160L, 320L), TrafficSnapshot(10_310L, 20_530L))

        assertEquals(NetworkSample(TrafficSnapshot(10_120L, 20_240L), 20L, 40L), missing)
        assertEquals(NetworkSample(TrafficSnapshot(10_140L, 20_280L), 20L, 40L), restored)
        assertEquals(NetworkSample(TrafficSnapshot(10_170L, 20_350L), 30L, 70L), next)
    }

    @Test
    fun `network stats invalid buckets and overflow do not produce zero snapshots`() {
        val types = intArrayOf(1, 0)
        assertNull(networkStatsCounters(types) { null })
        assertNull(networkStatsCounters(types) { TrafficSnapshot(-1L, 100L) })
        assertNull(networkStatsCounters(types) { TrafficSnapshot(Long.MAX_VALUE, 1L) })
        assertEquals(
            TrafficSnapshot(0L, 0L),
            networkStatsCounters(types) { TrafficSnapshot(0L, 0L) }?.total
        )
    }

    @Test
    fun `interface changes preserve traffic from continuously observed counters`() {
        val sampler = NetworkSpeedSampler()
        sampler.sample(interfaces("wlan0" to InterfaceTraffic(100L, 200L)), 1_000L)

        val joined = sampler.sample(interfaces(
            "wlan0" to InterfaceTraffic(120L, 240L),
            "eth0" to InterfaceTraffic(9_000L, 9_000L)
        ), 2_000L)
        assertEquals(NetworkSample(TrafficSnapshot(120L, 240L), 20L, 40L), joined)

        val removed = sampler.sample(interfaces("wlan0" to InterfaceTraffic(140L, 280L)), 3_000L)
        assertEquals(NetworkSample(TrafficSnapshot(140L, 280L), 20L, 40L), removed)

        val reset = sampler.sample(interfaces("wlan0" to InterfaceTraffic(5L, 325L)), 4_000L)
        assertEquals(NetworkSample(TrafficSnapshot(140L, 325L), 0L, 45L), reset)
    }

    @Test
    fun `a previously unsupported direction starts a new baseline`() {
        val sampler = NetworkSpeedSampler()
        val ethernet = "eth0" to InterfaceTraffic(1L, 1L)
        sampler.sample(interfaces("wlan0" to InterfaceTraffic(null, 100L), ethernet), 1_000L)
        val recovered = sampler.sample(interfaces("wlan0" to InterfaceTraffic(50L, 110L), ethernet), 2_000L)
        assertEquals(NetworkSample(TrafficSnapshot(1L, 111L), 0L, 10L), recovered)
    }

    @Test
    fun `counter source switch establishes a new baseline`() {
        val sampler = NetworkSpeedSampler()
        sampler.sample(reading(1_000L, 2_000L), 1_000L)

        val switched = sampler.sample(
            reading(9_000_000_000L, 8_000_000_000L, TrafficSource.TOTAL_TRAFFIC_STATS),
            3_000L
        )
        val recovered = sampler.sample(
            reading(9_000_002_000L, 8_000_004_000L, TrafficSource.TOTAL_TRAFFIC_STATS),
            5_000L
        )

        assertEquals(0L, switched.rxBytesPerSecond)
        assertEquals(0L, switched.txBytesPerSecond)
        assertEquals(TrafficSnapshot(1_000L, 2_000L), switched.snapshot)
        assertEquals(1_000L, recovered.rxBytesPerSecond)
        assertEquals(2_000L, recovered.txBytesPerSecond)
        assertEquals(TrafficSnapshot(3_000L, 6_000L), recovered.snapshot)
    }

    @Test
    fun `rate calculation saturates instead of overflowing`() {
        val sampler = NetworkSpeedSampler()
        sampler.sample(reading(0L, 0L), 1_000L)

        val sample = sampler.sample(reading(Long.MAX_VALUE, Long.MAX_VALUE), 1_001L)

        assertEquals(Long.MAX_VALUE, sample.rxBytesPerSecond)
        assertEquals(Long.MAX_VALUE, sample.txBytesPerSecond)
    }

    @Test
    fun `brief missing samples reuse the last rate but stale speed expires`() {
        val sampler = NetworkSpeedSampler()
        sampler.sample(reading(1_000L, 2_000L), 1_000L)
        sampler.sample(reading(3_000L, 6_000L), 3_000L)

        assertEquals(1_000L, sampler.sample(null, 5_000L).rxBytesPerSecond)
        assertEquals(1_000L, sampler.sample(null, 7_000L).rxBytesPerSecond)
        assertEquals(0L, sampler.sample(null, 9_000L).rxBytesPerSecond)
    }

    @Test
    fun `selector ignores one transient source failure`() {
        val selector = TrafficSourceSelector(toleratedFailures = 1)
        var privilegedAvailable = true
        val candidates = listOf(
            TrafficSource.PRIVILEGED_PROC_NET_DEV,
            TrafficSource.TOTAL_TRAFFIC_STATS
        )
        val reader: (TrafficSource) -> TrafficCounters? = { source ->
            when (source) {
                TrafficSource.PRIVILEGED_PROC_NET_DEV ->
                    if (privilegedAvailable) TrafficCounters(TrafficSnapshot(10L, 20L)) else null
                else -> TrafficCounters(TrafficSnapshot(100L, 200L))
            }
        }

        assertEquals(TrafficSource.PRIVILEGED_PROC_NET_DEV, selector.read(candidates, reader)?.source)
        privilegedAvailable = false
        assertNull(selector.read(candidates, reader))
        assertEquals(TrafficSource.TOTAL_TRAFFIC_STATS, selector.read(candidates, reader)?.source)
    }

    @Test
    fun `selector returns to the preferred source after it recovers`() {
        val selector = TrafficSourceSelector(toleratedFailures = 0)
        var privilegedAvailable = false
        val candidates = listOf(
            TrafficSource.PRIVILEGED_PROC_NET_DEV,
            TrafficSource.TOTAL_TRAFFIC_STATS
        )
        val reader: (TrafficSource) -> TrafficCounters? = { source ->
            if (source == TrafficSource.PRIVILEGED_PROC_NET_DEV && !privilegedAvailable) null
            else TrafficCounters(TrafficSnapshot(10L, 20L))
        }

        assertEquals(TrafficSource.TOTAL_TRAFFIC_STATS, selector.read(candidates, reader)?.source)
        privilegedAvailable = true
        assertEquals(TrafficSource.PRIVILEGED_PROC_NET_DEV, selector.read(candidates, reader)?.source)
    }

    private fun reading(
        rx: Long,
        tx: Long,
        source: TrafficSource = TrafficSource.PRIVILEGED_PROC_NET_DEV
    ) = TrafficReading(TrafficCounters(TrafficSnapshot(rx, tx)), source)

    private fun interfaces(vararg entries: Pair<String, InterfaceTraffic>) = TrafficReading(
        checkNotNull(interfaceTrafficCounters(entries.toMap())), TrafficSource.PRIVILEGED_PROC_NET_DEV
    )
}
