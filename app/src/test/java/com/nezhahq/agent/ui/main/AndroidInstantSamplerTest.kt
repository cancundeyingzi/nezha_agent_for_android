package com.nezhahq.agent.ui.main

import org.junit.Assert.assertEquals
import org.junit.Test
import proto.Nezha.State_SensorTemperature

class AndroidInstantSamplerTest {
    @Test
    fun missingTemperatureNeverTurnsBatteryPercentageOrWattsIntoDegrees() {
        fun metric(name: String, value: Double) =
            State_SensorTemperature.newBuilder().setName(name).setTemperature(value).build()
        val other = listOf(metric("电池电量 (%)", 95.0), metric("电池充电功率 (W)", 22.0))
        assertEquals("N/A", previewTemperature(other))
        assertEquals("Battery 32.5°C", previewTemperature(other + metric("Battery", 32.5)))
    }
}
