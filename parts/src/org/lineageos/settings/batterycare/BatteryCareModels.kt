/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.batterycare

import android.os.BatteryManager

/**
 * Dynamically probed kernel hardware capabilities for battery & charging calibration.
 * Missing nodes gracefully hide or disable only the specific dependent action so
 * XiaomiParts remains 100% compatible with both stock and third-party sm6250 kernels.
 */
data class BatteryHardwareCapabilities(
    val hasFgReset: Boolean = false,
    val hasChargeFullWrite: Boolean = false,
    val hasApsdRerun: Boolean = false,
    val hasRerunAicl: Boolean = false,
    val hasInputSuspend: Boolean = false,
    val hasChargingEnabled: Boolean = false,
    val hasBmsOcv: Boolean = false,
    val hasEsr: Boolean = false,
    val hasVerifyChip: Boolean = false,
    val batteryDir: String? = null,
    val bmsDir: String? = null,
    val usbDir: String? = null,
) {
    val canRenegotiateCharger: Boolean
        get() = hasApsdRerun || hasRerunAicl

    val canSoftResetPath: Boolean
        get() = hasInputSuspend || hasChargingEnabled
}

/**
 * Coherent point-in-time snapshot of live battery, fuel-gauge, and charger telemetry.
 *
 * Polarity convention for all current fields:
 *   positive (+) = charging into battery
 *   negative (-) = discharging from battery
 */
data class BatteryLiveSnapshot(
    val timestampMs: Long = System.currentTimeMillis(),
    val status: Int = BatteryManager.BATTERY_STATUS_UNKNOWN,
    val health: Int = BatteryManager.BATTERY_HEALTH_UNKNOWN,
    val isPlugged: Boolean = false,
    val isBypassActive: Boolean = false,
    val isInputSuspended: Boolean = false,
    // State-of-charge sources (0..100%)
    val uiCapacityPct: Int = -1,
    val rawCapacityPct: Float? = null,
    val realCapacityPct: Int? = null,
    val ccSocPct: Float? = null,
    val ocvEstimatedPct: Float? = null,
    val socDriftPct: Float = 0f,
    // Voltage (mV), Current (mA), Power (mW)
    val voltageMv: Int = -1,
    val voltageOcvMv: Int = -1,
    val voltageVphMv: Int = -1,
    val voltageMaxMv: Int = -1,
    val currentNowMa: Int? = null,
    val currentAvgMa: Int? = null,
    val batteryPowerMw: Int? = null,
    // Charger & USB input
    val chargerProtocol: String? = null,
    val realUsbType: String? = null,
    val usbVoltageMv: Int = -1,
    val usbCurrentMa: Int? = null,
    val usbSettledCurrentMa: Int = -1,
    val usbMaxCurrentMa: Int = -1,
    val usbPowerMw: Int? = null,
    val pdActive: Int = 0,
    val moistureDetected: Int = -1,
    val connectorHealth: String? = null,
    // Health, Capacity, ESR, Thermal, Verification
    val sohPct: Int = -1,
    val designCapacityMah: Int = -1,
    val fullCapacityMah: Int = -1,
    val chargeCounterMah: Int = -1,
    val cycleCount: Int = -1,
    val battAgeLevel: Int = -1,
    val esrActualMohm: Int = -1,
    val esrNominalMohm: Int = -1,
    val tempTenthsC: Int = Int.MIN_VALUE,
    val chargerTempTenthsC: Int = Int.MIN_VALUE,
    val systemTempLevel: Int = -1,
    val dieHealth: String? = null,
    val skinHealth: String? = null,
    val authenticStatus: Int = -1, // 1 = authentic, 0 = unverified/failed, -1 = N/A
    val chipOk: Int = -1, // 1 = DS28E16 present & ok, 2 = board without verify IC
    val batteryModel: String? = null,
) {
    val tempC: Float?
        get() = if (tempTenthsC != Int.MIN_VALUE) tempTenthsC / 10f else null

    val chargerTempC: Float?
        get() = if (chargerTempTenthsC != Int.MIN_VALUE) chargerTempTenthsC / 10f else null

    val batteryPowerWatts: Float?
        get() = batteryPowerMw?.let { it / 1000f }

    val usbPowerWatts: Float?
        get() = usbPowerMw?.let { it / 1000f }

    val isThermalThrottled: Boolean
        get() = systemTempLevel >= 4 || (tempC != null && tempC!! >= 43.0f)

    val hasSignificantSocDrift: Boolean
        get() = socDriftPct >= 8.0f

    val hasModerateSocDrift: Boolean
        get() = socDriftPct >= 4.0f && socDriftPct < 8.0f
}

enum class HealthGrade {
    EXCELLENT,
    GOOD,
    FAIR,
    DEGRADED,
}

data class HealthAuditReport(
    val timestampMs: Long,
    val score: Int, // 0..100
    val grade: HealthGrade,
    val sohPct: Int,
    val designCapacityMah: Int,
    val fullCapacityMah: Int,
    val esrActualMohm: Int,
    val esrNominalMohm: Int,
    val dynamicImpedanceMohm: Int, // Measured live |V_ocv - V_now| / |I_now| under load
    val cycleCount: Int,
    val battAgeLevel: Int,
    val maxTempC: Float?,
    val authenticStatus: Int,
    val chipOk: Int,
    val socDriftPct: Float,
    val issues: List<HealthIssue>,
)

enum class HealthIssue {
    LOW_CAPACITY_SOH,
    HIGH_ESR_RESISTANCE,
    HIGH_VOLTAGE_SAG,
    HIGH_CYCLE_COUNT,
    SOC_DRIFT_DETECTED,
    THERMAL_ELEVATED,
    MOISTURE_OR_PORT_ISSUE,
    UNVERIFIED_CELL,
}

enum class FakeChargeVerdict {
    FAST_HEALTHY,
    NORMAL_HEALTHY,
    SLOW_WEAK_ADAPTER,
    FAKE_OR_UNSTABLE,
    BYPASS_OR_LIMITED,
    NOT_PLUGGED,
}

enum class FakeChargeReason {
    DRAINING_WHILE_PLUGGED,
    NET_ZERO_CURRENT,
    USB_FLOATING_ADAPTER,
    VBUS_VOLTAGE_COLLAPSE,
    AICL_CURRENT_COLLAPSE,
    UNSTABLE_CURRENT_JITTER,
    POOR_PATH_EFFICIENCY,
    PORT_MOISTURE_DETECTED,
    THERMAL_THROTTLING,
    HIGH_SOC_TAPERING,
    BYPASS_CHARGING_ACTIVE,
}

data class ChargerDiagnosticReport(
    val timestampMs: Long,
    val verdict: FakeChargeVerdict,
    val protocol: String,
    val avgBatteryCurrentMa: Int,
    val minBatteryCurrentMa: Int,
    val maxBatteryCurrentMa: Int,
    val avgBatteryPowerW: Float,
    val peakBatteryPowerW: Float,
    val avgUsbVoltageV: Float,
    val minUsbVoltageV: Float,
    val avgUsbPowerW: Float,
    val settledIclMa: Int,
    val maxIclMa: Int,
    val stabilityScore: Int, // 0..100
    val efficiencyPct: Int, // -1 if unavailable
    val reasons: List<FakeChargeReason>,
) {
    val isFakeOrFaulty: Boolean
        get() = verdict == FakeChargeVerdict.FAKE_OR_UNSTABLE
}

data class RecalibrationResult(
    val success: Boolean,
    val before: BatteryLiveSnapshot,
    val after: BatteryLiveSnapshot,
    val detailCode: String = "",
)

enum class GuidedCalibrationStage(val stepIndex: Int) {
    IDLE(0),
    DISCHARGING_TO_LOW(1),
    CHARGING_TO_SATURATION(2),
    RESTING_OCV(3),
    READY_TO_FINALIZE(4),
    COMPLETED(5),
    ;

    companion object {
        fun fromName(name: String?): GuidedCalibrationStage =
            entries.firstOrNull { it.name == name } ?: IDLE
    }
}

data class GuidedCalibrationProgress(
    val stage: GuidedCalibrationStage = GuidedCalibrationStage.IDLE,
    val startedAtMs: Long = 0L,
    val saturationStartedAtMs: Long = 0L,
    val restStartedAtMs: Long = 0L,
    val lastCompletedAtMs: Long = 0L,
) {
    val isActive: Boolean
        get() = stage != GuidedCalibrationStage.IDLE && stage != GuidedCalibrationStage.COMPLETED
}

data class BatteryCareConfig(
    val fakeChargeGuardEnabled: Boolean = true,
)
