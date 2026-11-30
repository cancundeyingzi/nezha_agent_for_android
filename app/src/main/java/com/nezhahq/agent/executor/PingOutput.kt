package com.nezhahq.agent.executor

/**
 * The round-trip time the system `ping` printed for its reply, in milliseconds.
 *
 * The probe's delay is the network round trip. Timing the whole `ping` process instead adds fork,
 * exec and name resolution to every sample, which is most of the reading on a fast link.
 *
 * Returns null when the output carries no reply line, so the caller can decide what an unparsed
 * success means rather than report a made-up number.
 */
internal fun parsePingRoundTripMillis(output: String): Float? =
    ROUND_TRIP_TIME.find(output)?.groupValues?.get(1)?.toFloatOrNull()

private val ROUND_TRIP_TIME = Regex("""\btime[=<]\s*([0-9]+(?:\.[0-9]+)?)\s*ms\b""")
