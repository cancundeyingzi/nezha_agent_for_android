package com.nezhahq.agent.collector

import java.io.File

internal data class TrafficSnapshot(
    val rxBytes: Long,
    val txBytes: Long
)

internal data class InterfaceTraffic(val rxBytes: Long?, val txBytes: Long?)

internal data class TrafficCounters(
    val total: TrafficSnapshot,
    val interfaces: Map<String, InterfaceTraffic>? = null
)

internal fun interfaceTrafficCounters(interfaces: Map<String, InterfaceTraffic>): TrafficCounters? {
    var rx = 0L
    var tx = 0L
    var hasRx = false
    var hasTx = false
    for ((interfaceRx, interfaceTx) in interfaces.values) {
        if (interfaceRx != null) {
            rx = addWithoutOverflow(rx, interfaceRx) ?: return null
            hasRx = true
        }
        if (interfaceTx != null) {
            tx = addWithoutOverflow(tx, interfaceTx) ?: return null
            hasTx = true
        }
    }
    return if (hasRx && hasTx) TrafficCounters(TrafficSnapshot(rx, tx), interfaces) else null
}

/** Reads and aggregates physical network counters exposed by `/proc/net/dev`. */
internal object ProcNetDevReader {
    private val fieldSeparator = Regex("\\s+")
    private val sourceFile = File("/proc/net/dev")

    fun read(): TrafficCounters? = runCatching { parse(sourceFile.readText()) }.getOrNull()

    internal fun parse(content: String): TrafficCounters? =
        interfaceTrafficCounters(content.lineSequence().mapNotNull(::parseLine).toMap())

    private fun parseLine(line: String): Pair<String, InterfaceTraffic>? {
        val separatorIndex = line.indexOf(':')
        if (separatorIndex <= 0) return null

        val interfaceName = line.substring(0, separatorIndex).trim()
        if (interfaceName.isEmpty() || shouldIgnore(interfaceName)) return null

        val fields = line.substring(separatorIndex + 1)
            .trim()
            .split(fieldSeparator)
        if (fields.size < 9) return null

        val rxBytes = fields[0].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        val txBytes = fields[8].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        return interfaceName to InterfaceTraffic(rxBytes, txBytes)
    }

    private fun shouldIgnore(interfaceName: String): Boolean = isIgnoredTrafficInterface(interfaceName)
}

internal fun isIgnoredTrafficInterface(interfaceName: String): Boolean =
    interfaceName == "lo" || interfaceName.startsWith("tun")
