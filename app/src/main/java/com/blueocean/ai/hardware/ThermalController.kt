package com.blueocean.ai.hardware

import android.content.Context
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThermalBand(
    val label: String,
    val threadMultiplier: Float,
    val pauseAmbientShader: Boolean,
    val pauseBackgroundSwarm: Boolean,
    val cooldownDelayMs: Long
) {
    NOMINAL("Nominal", 1.0f, false, false, 0L),
    SOFT_THROTTLE("Warm · Adaptive", 0.75f, true, true, 0L),
    HARD_THROTTLE("Hot · Cooling", 0.50f, true, true, 120L),
    CRITICAL("Thermal Pause", 0.25f, true, true, 500L)
}

/**
 * Hysteresis thermal controller adapted to non-root Android PowerManager APIs
 * with defensive runCatching guards for OEM thermal service quirks.
 */
class ThermalController(context: Context) {
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val _band = MutableStateFlow(ThermalBand.NOMINAL)
    val band: StateFlow<ThermalBand> = _band.asStateFlow()

    private val _headroom = MutableStateFlow(0.0f)
    val headroom: StateFlow<Float> = _headroom.asStateFlow()

    private var lastHeadroomPollMs = 0L

    private val listener = PowerManager.OnThermalStatusChangedListener { status ->
        _band.value = mapStatus(status)
    }

    fun start() {
        runCatching {
            val pm = powerManager ?: return@runCatching
            _band.value = mapStatus(pm.currentThermalStatus)
            pm.addThermalStatusListener(listener)
            pollHeadroomIfAllowed()
        }
    }

    fun stop() {
        runCatching { powerManager?.removeThermalStatusListener(listener) }
    }

    /** Android requires >= 10s interval between getThermalHeadroom calls or it returns NaN. */
    fun pollHeadroomIfAllowed(nowMs: Long = System.currentTimeMillis()): Float {
        if (nowMs - lastHeadroomPollMs < 10_500L) return _headroom.value
        lastHeadroomPollMs = nowMs
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val h = powerManager?.getThermalHeadroom(10) ?: Float.NaN
                if (!h.isNaN() && h >= 0f) {
                    _headroom.value = h
                    if (h > 1.0f && _band.value.ordinal < ThermalBand.HARD_THROTTLE.ordinal) {
                        _band.value = ThermalBand.HARD_THROTTLE
                    } else if (h > 0.92f && _band.value == ThermalBand.NOMINAL) {
                        _band.value = ThermalBand.SOFT_THROTTLE
                    }
                }
            }
        }
        return _headroom.value
    }

    fun effectiveThreads(baseThreads: Int): Int {
        val scaled = (baseThreads * _band.value.threadMultiplier).toInt()
        return scaled.coerceAtLeast(2)
    }

    companion object {
        fun mapStatus(status: Int): ThermalBand = when (status) {
            PowerManager.THERMAL_STATUS_NONE,
            PowerManager.THERMAL_STATUS_LIGHT -> ThermalBand.NOMINAL
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalBand.SOFT_THROTTLE
            PowerManager.THERMAL_STATUS_SEVERE -> ThermalBand.HARD_THROTTLE
            else -> ThermalBand.CRITICAL
        }
    }
}
