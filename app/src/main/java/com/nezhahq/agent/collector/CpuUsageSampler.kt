package com.nezhahq.agent.collector

/** Stateful `/proc/stat` sampler. A valid baseline is required before usage is reported. */
internal class CpuUsageSampler {
    private var baseline: CpuCounters? = null
    private var lastUsage = 0.0
    private var consecutiveInvalidSamples = 0

    fun sample(line: String?): Double {
        val current = parse(line)
        val previous = baseline
        // Never subtract unlike layouts, e.g. when one shell response ends mid-line.
        if (current == null || (previous != null && current.values.size != previous.values.size)) {
            if (consecutiveInvalidSamples++ >= MAX_TOLERATED_INVALID_SAMPLES) {
                baseline = null
                lastUsage = 0.0
                consecutiveInvalidSamples = 0
            }
            return lastUsage
        }

        consecutiveInvalidSamples = 0
        baseline = current
        if (previous == null || current.values.indices.any { current.values[it] < previous.values[it] }) {
            lastUsage = 0.0
            return lastUsage
        }

        val totalDelta = current.total - previous.total
        val idleDelta = current.idle - previous.idle
        if (totalDelta <= 0L || idleDelta < 0L || idleDelta > totalDelta) return lastUsage

        lastUsage = ((totalDelta - idleDelta).toDouble() * 100.0 / totalDelta.toDouble())
            .coerceIn(0.0, 100.0)
        return lastUsage
    }

    private fun parse(line: String?): CpuCounters? {
        if (line.isNullOrBlank()) return null
        val fields = line.trim().split(WHITESPACE)
        if (fields.size < REQUIRED_FIELD_COUNT + 1 || fields[0] != "cpu") return null

        val values = LongArray(minOf(COUNTER_COUNT, fields.size - 1))
        for (index in values.indices) {
            val value = fields[index + 1].toLongOrNull() ?: return null
            if (value < 0L) return null
            values[index] = value
        }

        val total = values.fold(0L) { sum, value -> addWithoutOverflow(sum, value) ?: return null }
        val idle = addWithoutOverflow(values[IDLE_INDEX], values.getOrNull(IOWAIT_INDEX) ?: 0L) ?: return null
        return CpuCounters(values, total, idle)
    }

    private class CpuCounters(
        val values: LongArray,
        val total: Long,
        val idle: Long
    )

    private companion object {
        val WHITESPACE = Regex("\\s+")
        const val REQUIRED_FIELD_COUNT = 4
        const val COUNTER_COUNT = 8
        const val IDLE_INDEX = 3
        const val IOWAIT_INDEX = 4
        const val MAX_TOLERATED_INVALID_SAMPLES = 2
    }
}
