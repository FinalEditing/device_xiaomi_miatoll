/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.batterycare

import android.content.Context
import android.content.SharedPreferences
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.ServiceManager
import android.util.Log
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Central coordinator for hardware battery calibration, multi-factor health auditing,
 * charger/cable quality benchmarking, fake-charging detection, guided capacity learning,
 * and Android BatteryStats reset.
 */
class BatteryCareManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val prefs: SharedPreferences = appContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "XiaomiParts-BatteryCare").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)

    @Volatile
    var lastLiveSnapshot: BatteryLiveSnapshot? = null
        private set

    @Volatile
    var activeFakeChargeAlert: ChargerDiagnosticReport? = null
        private set

    val capabilities: BatteryHardwareCapabilities
        get() = BatteryCareNode.probe()

    fun isBusy(): Boolean = busy.get()

    fun loadConfig(): BatteryCareConfig = BatteryCareConfig(
        fakeChargeGuardEnabled = prefs.getBoolean(KEY_FAKE_CHARGE_GUARD, true),
    )

    fun setFakeChargeGuardEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FAKE_CHARGE_GUARD, enabled).apply()
        if (!enabled) {
            clearActiveFakeChargeAlert()
        }
        BatteryCareSummaryProvider.notifyChanged(appContext)
    }

    fun captureSnapshot(): BatteryLiveSnapshot {
        val snap = BatteryCareNode.readSnapshot(appContext)
        lastLiveSnapshot = snap
        updateGuidedCalibrationIfActive(snap)
        return snap
    }

    /**
     * Safety restoration called on every boot (`BootCompletedReceiver`):
     * guarantees `input_suspend` / `charging_enabled` are never left stuck if the device
     * rebooted unexpectedly in the middle of a soft charger path reset pulse.
     */
    fun restoreSafetyStateOnBoot() {
        worker.execute {
            if (prefs.getBoolean(KEY_CHARGER_RESET_IN_PROGRESS, false)) {
                Log.w(TAG, "Detected interrupted charger path reset; restoring charging path on boot")
                BatteryCareNode.setInputSuspend(false)
                BatteryCareNode.setChargingEnabled(true)
                prefs.edit().putBoolean(KEY_CHARGER_RESET_IN_PROGRESS, false).apply()
            }
            val snap = BatteryCareNode.readSnapshot(appContext)
            lastLiveSnapshot = snap
            updateGuidedCalibrationIfActive(snap)
            BatteryCareSummaryProvider.notifyChanged(appContext)
        }
    }

    // ---- 1. Hardware Fuel Gauge Reset (`bms/fg_reset`) ----

    fun runFuelGaugeReset(onResult: (RecalibrationResult) -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            try {
                val before = BatteryCareNode.readSnapshot(appContext)
                val ok = BatteryCareNode.triggerFuelGaugeReset()
                if (ok) {
                    // Allow PMI632 S7 PON OCV sampling + hvdcp_opti daemon sync
                    Thread.sleep(2500L)
                }
                val after = BatteryCareNode.readSnapshot(appContext)
                lastLiveSnapshot = after
                if (ok) {
                    prefs.edit().putLong(KEY_LAST_FG_RESET_MS, System.currentTimeMillis()).apply()
                    BatteryCareSummaryProvider.notifyChanged(appContext)
                }
                val res = RecalibrationResult(ok, before, after, if (ok) "ok" else "write_failed")
                mainHandler.post { onResult(res) }
            } catch (e: Exception) {
                Log.e(TAG, "Fuel gauge reset failed", e)
                val snap = BatteryCareNode.readSnapshot(appContext)
                mainHandler.post { onResult(RecalibrationResult(false, snap, snap, e.message ?: "error")) }
            } finally {
                busy.set(false)
            }
        }
    }

    /**
     * Advanced battery-replacement action: restores QG SDAM learned full capacity toward
     * design capacity and immediately runs hardware fuel-gauge reset.
     */
    fun resetLearnedCapacity(onResult: (RecalibrationResult) -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            try {
                val before = BatteryCareNode.readSnapshot(appContext)
                val targetMah = if (before.designCapacityMah > 0) before.designCapacityMah else 5020
                val wroteCap = BatteryCareNode.resetLearnedCapacityToDesign(targetMah)
                if (wroteCap) {
                    Thread.sleep(400L)
                    BatteryCareNode.triggerFuelGaugeReset()
                    Thread.sleep(2200L)
                }
                val after = BatteryCareNode.readSnapshot(appContext)
                lastLiveSnapshot = after
                if (wroteCap) {
                    prefs.edit().putLong(KEY_LAST_FG_RESET_MS, System.currentTimeMillis()).apply()
                    BatteryCareSummaryProvider.notifyChanged(appContext)
                }
                val res = RecalibrationResult(
                    wroteCap,
                    before,
                    after,
                    if (wroteCap) "ok" else "write_failed",
                )
                mainHandler.post { onResult(res) }
            } catch (e: Exception) {
                Log.e(TAG, "Reset learned capacity failed", e)
                val snap = BatteryCareNode.readSnapshot(appContext)
                mainHandler.post { onResult(RecalibrationResult(false, snap, snap, e.message ?: "error")) }
            } finally {
                busy.set(false)
            }
        }
    }

    // ---- 2. Android BatteryStats Reset (In-Process Binder Dump) ----

    fun resetAndroidBatteryStats(onResult: (Boolean) -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            val success = executeBatteryStatsReset()
            if (success) {
                prefs.edit().putLong(KEY_LAST_STATS_RESET_MS, System.currentTimeMillis()).apply()
            }
            busy.set(false)
            mainHandler.post { onResult(success) }
        }
    }

    private fun executeBatteryStatsReset(): Boolean {
        val binder = ServiceManager.getService("batterystats") ?: run {
            Log.w(TAG, "batterystats service unavailable")
            return false
        }
        return dumpBinderCommand(binder, arrayOf("--reset-all")) ||
            dumpBinderCommand(binder, arrayOf("--reset"))
    }

    private fun dumpBinderCommand(binder: android.os.IBinder, args: Array<String>): Boolean {
        var pipe: Array<ParcelFileDescriptor>? = null
        return try {
            pipe = ParcelFileDescriptor.createPipe()
            val readEnd = pipe[0]
            val writeEnd = pipe[1]
            // Drain read end on a short helper thread so large outputs never block binder dump
            val drainThread = Thread {
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { input ->
                        val buf = ByteArray(1024)
                        while (input.read(buf) != -1) {
                            // discard output
                        }
                    }
                } catch (_: IOException) {
                }
            }.apply { isDaemon = true; start() }

            try {
                binder.dump(writeEnd.fileDescriptor, args)
            } finally {
                try {
                    writeEnd.close()
                } catch (_: IOException) {
                }
            }
            drainThread.join(1500L)
            Log.i(TAG, "batterystats ${args.joinToString(" ")} completed")
            true
        } catch (e: Exception) {
            Log.w(TAG, "batterystats ${args.joinToString(" ")} failed: ${e.message}")
            pipe?.forEach {
                try {
                    it.close()
                } catch (_: IOException) {
                }
            }
            false
        }
    }

    // ---- 3. Charging Recalibration (APSD + AICL & Soft Path Reset) ----

    fun renegotiateCharger(onResult: (RecalibrationResult) -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            try {
                val before = BatteryCareNode.readSnapshot(appContext)
                if (!before.isPlugged) {
                    mainHandler.post {
                        onResult(RecalibrationResult(false, before, before, "not_plugged"))
                    }
                    return@execute
                }
                val apsdOk = BatteryCareNode.triggerApsdRerun()
                if (apsdOk) {
                    Thread.sleep(1300L)
                }
                val aiclOk = BatteryCareNode.triggerAiclRerun()
                if (aiclOk) {
                    Thread.sleep(1800L)
                } else if (apsdOk) {
                    Thread.sleep(1200L)
                }
                val after = BatteryCareNode.readSnapshot(appContext)
                lastLiveSnapshot = after
                val ok = apsdOk || aiclOk
                if (ok) {
                    clearActiveFakeChargeAlert()
                    prefs.edit().putLong(KEY_LAST_CHARGER_RECAL_MS, System.currentTimeMillis()).apply()
                    BatteryCareSummaryProvider.notifyChanged(appContext)
                }
                mainHandler.post {
                    onResult(RecalibrationResult(ok, before, after, if (ok) "ok" else "write_failed"))
                }
            } catch (e: Exception) {
                Log.e(TAG, "Charger re-negotiation failed", e)
                val snap = BatteryCareNode.readSnapshot(appContext)
                mainHandler.post { onResult(RecalibrationResult(false, snap, snap, e.message ?: "error")) }
            } finally {
                busy.set(false)
            }
        }
    }

    fun softResetChargerPath(onResult: (RecalibrationResult) -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            val before = BatteryCareNode.readSnapshot(appContext)
            if (!before.isPlugged) {
                busy.set(false)
                mainHandler.post {
                    onResult(RecalibrationResult(false, before, before, "not_plugged"))
                }
                return@execute
            }

            val caps = BatteryCareNode.probe()
            var toggled = false
            prefs.edit().putBoolean(KEY_CHARGER_RESET_IN_PROGRESS, true).commit()
            try {
                if (caps.hasInputSuspend) {
                    toggled = BatteryCareNode.setInputSuspend(true)
                    if (toggled) {
                        Thread.sleep(1500L)
                    }
                } else if (caps.hasChargingEnabled) {
                    toggled = BatteryCareNode.setChargingEnabled(false)
                    if (toggled) {
                        Thread.sleep(1500L)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Soft charger path pause failed", e)
            } finally {
                // Always restore power path regardless of errors
                if (caps.hasInputSuspend) {
                    BatteryCareNode.setInputSuspend(false)
                }
                if (caps.hasChargingEnabled) {
                    BatteryCareNode.setChargingEnabled(true)
                }
                prefs.edit().putBoolean(KEY_CHARGER_RESET_IN_PROGRESS, false).commit()
            }

            try {
                if (toggled) {
                    Thread.sleep(1200L)
                    BatteryCareNode.triggerApsdRerun()
                    Thread.sleep(1200L)
                    BatteryCareNode.triggerAiclRerun()
                    Thread.sleep(1800L)
                }
            } catch (_: InterruptedException) {
            }

            val after = BatteryCareNode.readSnapshot(appContext)
            lastLiveSnapshot = after
            if (toggled) {
                clearActiveFakeChargeAlert()
                prefs.edit().putLong(KEY_LAST_CHARGER_RECAL_MS, System.currentTimeMillis()).apply()
                BatteryCareSummaryProvider.notifyChanged(appContext)
            }
            busy.set(false)
            mainHandler.post {
                onResult(RecalibrationResult(toggled, before, after, if (toggled) "ok" else "write_failed"))
            }
        }
    }

    // ---- 4. Comprehensive Multi-Factor Battery Health Re-Check (10s) ----

    fun runHealthAudit(
        onProgress: (step: Int, total: Int, snap: BatteryLiveSnapshot) -> Unit,
        onResult: (HealthAuditReport) -> Unit,
    ) {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            try {
                val totalSteps = 10
                val samples = ArrayList<BatteryLiveSnapshot>(totalSteps)
                val dynImpedanceSamples = ArrayList<Int>()
                var maxTemp: Float? = null

                for (i in 1..totalSteps) {
                    val snap = BatteryCareNode.readSnapshot(appContext)
                    lastLiveSnapshot = snap
                    samples.add(snap)

                    snap.tempC?.let { t ->
                        if (maxTemp == null || t > maxTemp!!) maxTemp = t
                    }

                    // Dynamic load impedance: R_dyn (mOhm) = |V_ocv - V_now| (mV) * 1000 / |I_now| (mA)
                    val curMa = snap.currentNowMa
                    if (snap.voltageOcvMv > 0 && snap.voltageMv > 0 &&
                        curMa != null && abs(curMa) >= 250
                    ) {
                        val deltaMv = abs(snap.voltageOcvMv - snap.voltageMv)
                        val rDyn = ((deltaMv * 1000L) / abs(curMa)).toInt()
                        if (rDyn in 15..1500) {
                            dynImpedanceSamples.add(rDyn)
                        }
                    }

                    mainHandler.post { onProgress(i, totalSteps, snap) }
                    if (i < totalSteps) {
                        Thread.sleep(950L)
                    }
                }

                val latest = samples.last()
                val report = buildHealthReport(latest, dynImpedanceSamples, maxTemp)
                saveLastHealthReport(report)
                BatteryCareSummaryProvider.notifyChanged(appContext)
                mainHandler.post { onResult(report) }
            } catch (e: Exception) {
                Log.e(TAG, "Health audit failed", e)
            } finally {
                busy.set(false)
            }
        }
    }

    private fun buildHealthReport(
        snap: BatteryLiveSnapshot,
        dynImpedanceSamples: List<Int>,
        maxTempC: Float?,
    ): HealthAuditReport {
        val issues = ArrayList<HealthIssue>()

        val effectiveSoh = when {
            snap.sohPct in 1..100 -> snap.sohPct
            snap.fullCapacityMah > 0 && snap.designCapacityMah > 0 ->
                ((snap.fullCapacityMah * 100.0) / snap.designCapacityMah).roundToInt().coerceIn(1, 100)
            else -> -1
        }
        val dynImpedanceMohm = if (dynImpedanceSamples.isNotEmpty()) {
            dynImpedanceSamples.sorted()[dynImpedanceSamples.size / 2] // median resists spikes
        } else {
            -1
        }

        // Start from capacity-anchored baseline (or 90 if kernel lacks SoH/FCC)
        var score = if (effectiveSoh in 1..100) effectiveSoh else 90

        if (effectiveSoh in 1..79) {
            issues.add(HealthIssue.LOW_CAPACITY_SOH)
        }

        // ESR penalty
        val esrRef = if (snap.esrNominalMohm > 0) snap.esrNominalMohm else 140
        if (snap.esrActualMohm > 0) {
            when {
                snap.esrActualMohm > (esrRef * 2.4f) || snap.esrActualMohm > 380 -> {
                    score -= 16
                    issues.add(HealthIssue.HIGH_ESR_RESISTANCE)
                }
                snap.esrActualMohm > (esrRef * 1.7f) || snap.esrActualMohm > 260 -> {
                    score -= 8
                    issues.add(HealthIssue.HIGH_ESR_RESISTANCE)
                }
            }
        }

        // Dynamic voltage sag impedance penalty
        if (dynImpedanceMohm > 320) {
            score -= 10
            issues.add(HealthIssue.HIGH_VOLTAGE_SAG)
        } else if (dynImpedanceMohm > 230) {
            score -= 4
        }

        // Cycle count penalty (only light weight since SoH already reflects capacity fade)
        if (snap.cycleCount >= 800) {
            score -= 8
            issues.add(HealthIssue.HIGH_CYCLE_COUNT)
        } else if (snap.cycleCount >= 500) {
            score -= 4
            issues.add(HealthIssue.HIGH_CYCLE_COUNT)
        }

        // SOC drift flag
        if (snap.hasSignificantSocDrift) {
            score -= 4
            issues.add(HealthIssue.SOC_DRIFT_DETECTED)
        }

        // Thermal & connector health
        if (maxTempC != null && maxTempC >= 44.0f) {
            score -= 6
            issues.add(HealthIssue.THERMAL_ELEVATED)
        }
        if (snap.moistureDetected > 0) {
            score -= 6
            issues.add(HealthIssue.MOISTURE_OR_PORT_ISSUE)
        }
        if (snap.chipOk == 1 && snap.authenticStatus == 0) {
            score -= 10
            issues.add(HealthIssue.UNVERIFIED_CELL)
        }

        val clampedScore = score.coerceIn(10, 100)
        val grade = when {
            clampedScore >= 88 && issues.none {
                it == HealthIssue.LOW_CAPACITY_SOH || it == HealthIssue.HIGH_ESR_RESISTANCE
            } -> HealthGrade.EXCELLENT
            clampedScore >= 78 -> HealthGrade.GOOD
            clampedScore >= 65 -> HealthGrade.FAIR
            else -> HealthGrade.DEGRADED
        }

        return HealthAuditReport(
            timestampMs = System.currentTimeMillis(),
            score = clampedScore,
            grade = grade,
            sohPct = effectiveSoh,
            designCapacityMah = snap.designCapacityMah,
            fullCapacityMah = snap.fullCapacityMah,
            esrActualMohm = snap.esrActualMohm,
            esrNominalMohm = snap.esrNominalMohm,
            dynamicImpedanceMohm = dynImpedanceMohm,
            cycleCount = snap.cycleCount,
            battAgeLevel = snap.battAgeLevel,
            maxTempC = maxTempC,
            authenticStatus = snap.authenticStatus,
            chipOk = snap.chipOk,
            socDriftPct = snap.socDriftPct,
            issues = issues,
        )
    }

    // ---- 5. Charger & Cable Quality Benchmark + Fake-Charging Detection ----

    fun runChargerBenchmark(
        durationSamples: Int = 30,
        intervalMs: Long = 500L,
        onSample: (step: Int, total: Int, snap: BatteryLiveSnapshot) -> Unit,
        onResult: (ChargerDiagnosticReport) -> Unit,
    ) {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            try {
                val samples = ArrayList<BatteryLiveSnapshot>(durationSamples)
                for (i in 1..durationSamples) {
                    val snap = BatteryCareNode.readSnapshot(appContext)
                    lastLiveSnapshot = snap
                    if (!snap.isPlugged) {
                        val notPlugged = ChargerDiagnosticReport(
                            timestampMs = System.currentTimeMillis(),
                            verdict = FakeChargeVerdict.NOT_PLUGGED,
                            protocol = "",
                            avgBatteryCurrentMa = 0,
                            minBatteryCurrentMa = 0,
                            maxBatteryCurrentMa = 0,
                            avgBatteryPowerW = 0f,
                            peakBatteryPowerW = 0f,
                            avgUsbVoltageV = 0f,
                            minUsbVoltageV = 0f,
                            avgUsbPowerW = 0f,
                            settledIclMa = -1,
                            maxIclMa = -1,
                            stabilityScore = 0,
                            efficiencyPct = -1,
                            reasons = emptyList(),
                        )
                        mainHandler.post { onResult(notPlugged) }
                        return@execute
                    }
                    samples.add(snap)
                    mainHandler.post { onSample(i, durationSamples, snap) }
                    if (i < durationSamples) {
                        Thread.sleep(intervalMs)
                    }
                }
                val report = analyzeChargerSamples(samples)
                saveLastChargerReport(report)
                if (report.isFakeOrFaulty) {
                    activeFakeChargeAlert = report
                } else {
                    activeFakeChargeAlert = null
                }
                BatteryCareSummaryProvider.notifyChanged(appContext)
                mainHandler.post { onResult(report) }
            } catch (e: Exception) {
                Log.e(TAG, "Charger benchmark failed", e)
            } finally {
                busy.set(false)
            }
        }
    }

    /**
     * Synchronous analysis helper also used by [FakeChargeGuardMonitor] on its background thread.
     */
    fun analyzeChargerSamples(samples: List<BatteryLiveSnapshot>): ChargerDiagnosticReport {
        val now = System.currentTimeMillis()
        if (samples.isEmpty() || samples.none { it.isPlugged }) {
            return ChargerDiagnosticReport(
                timestampMs = now,
                verdict = FakeChargeVerdict.NOT_PLUGGED,
                protocol = "",
                avgBatteryCurrentMa = 0,
                minBatteryCurrentMa = 0,
                maxBatteryCurrentMa = 0,
                avgBatteryPowerW = 0f,
                peakBatteryPowerW = 0f,
                avgUsbVoltageV = 0f,
                minUsbVoltageV = 0f,
                avgUsbPowerW = 0f,
                settledIclMa = -1,
                maxIclMa = -1,
                stabilityScore = 0,
                efficiencyPct = -1,
                reasons = emptyList(),
            )
        }

        val latest = samples.last()
        val protocol = latest.chargerProtocol ?: "USB"
        val currents = samples.mapNotNull { it.currentNowMa }
        val avgCurrent = if (currents.isNotEmpty()) currents.average().roundToInt() else 0
        val minCurrent = currents.minOrNull() ?: 0
        val maxCurrent = currents.maxOrNull() ?: 0

        val battPowersW = samples.mapNotNull { it.batteryPowerWatts }
        val avgBattW = if (battPowersW.isNotEmpty()) battPowersW.average().toFloat() else 0f
        val peakBattW = battPowersW.maxOrNull() ?: 0f

        val vbusListV = samples.filter { it.usbVoltageMv > 0 }.map { it.usbVoltageMv / 1000f }
        val avgVbusV = if (vbusListV.isNotEmpty()) vbusListV.average().toFloat() else 0f
        val minVbusV = vbusListV.minOrNull() ?: 0f

        val usbPowersW = samples.mapNotNull { it.usbPowerWatts }
        val avgUsbW = if (usbPowersW.isNotEmpty()) usbPowersW.average().toFloat() else 0f

        val settledIcl = samples.map { it.usbSettledCurrentMa }.filter { it > 0 }.average()
            .let { if (it.isNaN()) -1 else it.roundToInt() }
        val maxIcl = samples.map { it.usbMaxCurrentMa }.filter { it > 0 }.maxOrNull() ?: -1

        // Stability score from coefficient of variation + sudden zero-drop count
        val stabilityScore = computeCurrentStabilityScore(currents)

        // Conversion efficiency (only meaningful when USB input > 2W and battery net positive)
        val efficiencyPct = if (avgUsbW >= 2.0f && avgBattW > 0.2f) {
            ((avgBattW / avgUsbW) * 100f).roundToInt().coerceIn(5, 100)
        } else {
            -1
        }

        val reasons = ArrayList<FakeChargeReason>()
        val anyBypass = samples.any { it.isBypassActive || it.isInputSuspended }
        val anyThermal = samples.any { it.isThermalThrottled }
        val highSoc = latest.uiCapacityPct >= 95 || latest.status == BatteryManager.BATTERY_STATUS_FULL
        val anyMoisture = samples.any { it.moistureDetected > 0 }
        val isFloating = "USB_FLOAT".equals(latest.realUsbType, ignoreCase = true)

        if (anyBypass) reasons.add(FakeChargeReason.BYPASS_CHARGING_ACTIVE)
        if (anyThermal) reasons.add(FakeChargeReason.THERMAL_THROTTLING)
        if (highSoc) reasons.add(FakeChargeReason.HIGH_SOC_TAPERING)
        if (anyMoisture) reasons.add(FakeChargeReason.PORT_MOISTURE_DETECTED)

        // Short-circuit clean explanation if charging is intentionally limited
        if (anyBypass || highSoc) {
            return ChargerDiagnosticReport(
                timestampMs = now,
                verdict = FakeChargeVerdict.BYPASS_OR_LIMITED,
                protocol = protocol,
                avgBatteryCurrentMa = avgCurrent,
                minBatteryCurrentMa = minCurrent,
                maxBatteryCurrentMa = maxCurrent,
                avgBatteryPowerW = avgBattW,
                peakBatteryPowerW = peakBattW,
                avgUsbVoltageV = avgVbusV,
                minUsbVoltageV = minVbusV,
                avgUsbPowerW = avgUsbW,
                settledIclMa = settledIcl,
                maxIclMa = maxIcl,
                stabilityScore = stabilityScore,
                efficiencyPct = efficiencyPct,
                reasons = reasons,
            )
        }

        var fakeFaultScore = 0
        var slowScore = 0

        if (avgCurrent < -30) {
            reasons.add(FakeChargeReason.DRAINING_WHILE_PLUGGED)
            fakeFaultScore += 3
        } else if (avgCurrent < 120 && !anyThermal) {
            reasons.add(FakeChargeReason.NET_ZERO_CURRENT)
            fakeFaultScore += 2
        }

        if (isFloating) {
            reasons.add(FakeChargeReason.USB_FLOATING_ADAPTER)
            if (avgCurrent < 450) fakeFaultScore += 2 else slowScore += 2
        }

        if (minVbusV in 0.5f..4.48f) {
            reasons.add(FakeChargeReason.VBUS_VOLTAGE_COLLAPSE)
            fakeFaultScore += 2
        }

        if (settledIcl in 1..700 && maxIcl >= 1400 && !anyThermal) {
            reasons.add(FakeChargeReason.AICL_CURRENT_COLLAPSE)
            if (settledIcl < 500) fakeFaultScore += 1 else slowScore += 2
        }

        if (stabilityScore < 55 && currents.size >= 5) {
            reasons.add(FakeChargeReason.UNSTABLE_CURRENT_JITTER)
            fakeFaultScore += 2
        }

        if (efficiencyPct in 1..42 && avgUsbW >= 4.0f) {
            reasons.add(FakeChargeReason.POOR_PATH_EFFICIENCY)
            slowScore += 1
        }

        if (anyMoisture) {
            fakeFaultScore += 2
        }

        val verdict = when {
            fakeFaultScore >= 2 -> FakeChargeVerdict.FAKE_OR_UNSTABLE
            anyThermal && avgCurrent < 800 -> FakeChargeVerdict.BYPASS_OR_LIMITED
            slowScore >= 2 || avgBattW < 4.5f -> FakeChargeVerdict.SLOW_WEAK_ADAPTER
            avgBattW >= 12.0f || latest.pdActive > 0 ||
                protocol.contains("Quick Charge", ignoreCase = true) -> FakeChargeVerdict.FAST_HEALTHY
            else -> FakeChargeVerdict.NORMAL_HEALTHY
        }

        return ChargerDiagnosticReport(
            timestampMs = now,
            verdict = verdict,
            protocol = protocol,
            avgBatteryCurrentMa = avgCurrent,
            minBatteryCurrentMa = minCurrent,
            maxBatteryCurrentMa = maxCurrent,
            avgBatteryPowerW = avgBattW,
            peakBatteryPowerW = peakBattW,
            avgUsbVoltageV = avgVbusV,
            minUsbVoltageV = minVbusV,
            avgUsbPowerW = avgUsbW,
            settledIclMa = settledIcl,
            maxIclMa = maxIcl,
            stabilityScore = stabilityScore,
            efficiencyPct = efficiencyPct,
            reasons = reasons,
        )
    }

    private fun computeCurrentStabilityScore(currents: List<Int>): Int {
        if (currents.size < 3) return 100
        val mean = currents.average()
        val variance = currents.map { (it - mean) * (it - mean) }.average()
        val stdDev = sqrt(variance)
        val ref = maxOf(abs(mean), 250.0)
        val cv = stdDev / ref
        // Count abrupt sign flips or near-zero drops while charging
        val drops = currents.count { it <= 40 }
        val dropPenalty = if (mean > 200) (drops * 8) else 0
        val score = (100.0 - (cv * 85.0) - dropPenalty).roundToInt()
        return score.coerceIn(0, 100)
    }

    internal fun setActiveFakeChargeAlert(report: ChargerDiagnosticReport?) {
        activeFakeChargeAlert = report
        if (report != null) {
            saveLastChargerReport(report)
        }
        BatteryCareSummaryProvider.notifyChanged(appContext)
    }

    fun clearActiveFakeChargeAlert() {
        if (activeFakeChargeAlert != null) {
            activeFakeChargeAlert = null
            BatteryCareSummaryProvider.notifyChanged(appContext)
        }
    }

    // ---- 6. Guided Full Capacity Learning Calibration Assistant ----

    fun loadGuidedCalibration(): GuidedCalibrationProgress = GuidedCalibrationProgress(
        stage = GuidedCalibrationStage.fromName(prefs.getString(KEY_CAL_STAGE, null)),
        startedAtMs = prefs.getLong(KEY_CAL_STARTED_MS, 0L),
        saturationStartedAtMs = prefs.getLong(KEY_CAL_SAT_START_MS, 0L),
        restStartedAtMs = prefs.getLong(KEY_CAL_REST_START_MS, 0L),
        lastCompletedAtMs = prefs.getLong(KEY_CAL_COMPLETED_MS, 0L),
    )

    fun startGuidedCalibration(): GuidedCalibrationProgress {
        val snap = BatteryCareNode.readSnapshot(appContext)
        val now = System.currentTimeMillis()
        val initialStage = if (snap.uiCapacityPct in 0..15) {
            GuidedCalibrationStage.CHARGING_TO_SATURATION
        } else {
            GuidedCalibrationStage.DISCHARGING_TO_LOW
        }
        val progress = GuidedCalibrationProgress(
            stage = initialStage,
            startedAtMs = now,
            saturationStartedAtMs = 0L,
            restStartedAtMs = 0L,
            lastCompletedAtMs = prefs.getLong(KEY_CAL_COMPLETED_MS, 0L),
        )
        saveGuidedCalibration(progress)
        BatteryCareSummaryProvider.notifyChanged(appContext)
        return progress
    }

    fun cancelGuidedCalibration() {
        val completed = prefs.getLong(KEY_CAL_COMPLETED_MS, 0L)
        saveGuidedCalibration(
            GuidedCalibrationProgress(
                stage = GuidedCalibrationStage.IDLE,
                lastCompletedAtMs = completed,
            ),
        )
        BatteryCareSummaryProvider.notifyChanged(appContext)
    }

    /**
     * Advances the guided capacity-learning cycle based on real hardware state transitions.
     * Returns true when entering [GuidedCalibrationStage.RESTING_OCV] or [GuidedCalibrationStage.READY_TO_FINALIZE].
     */
    fun updateGuidedCalibrationIfActive(snap: BatteryLiveSnapshot): Boolean {
        val current = loadGuidedCalibration()
        if (!current.isActive) return false

        val now = System.currentTimeMillis()
        var next = current
        var notifyUser = false

        when (current.stage) {
            GuidedCalibrationStage.DISCHARGING_TO_LOW -> {
                if (snap.uiCapacityPct in 0..15) {
                    next = current.copy(stage = GuidedCalibrationStage.CHARGING_TO_SATURATION)
                }
            }
            GuidedCalibrationStage.CHARGING_TO_SATURATION -> {
                val atFull = snap.isPlugged &&
                    (snap.status == BatteryManager.BATTERY_STATUS_FULL || snap.uiCapacityPct >= 100)
                val lowCurrent = snap.currentNowMa == null || abs(snap.currentNowMa) <= 130
                if (atFull && lowCurrent) {
                    val satStart = if (current.saturationStartedAtMs > 0L) {
                        current.saturationStartedAtMs
                    } else {
                        now
                    }
                    if (now - satStart >= SATURATION_HOLD_MS) {
                        next = current.copy(
                            stage = GuidedCalibrationStage.RESTING_OCV,
                            saturationStartedAtMs = satStart,
                            restStartedAtMs = 0L,
                        )
                        notifyUser = true
                    } else if (current.saturationStartedAtMs == 0L) {
                        next = current.copy(saturationStartedAtMs = satStart)
                    }
                } else if (current.saturationStartedAtMs != 0L && snap.uiCapacityPct < 99) {
                    next = current.copy(saturationStartedAtMs = 0L)
                }
            }
            GuidedCalibrationStage.RESTING_OCV -> {
                if (!snap.isPlugged) {
                    val restStart = if (current.restStartedAtMs > 0L) {
                        current.restStartedAtMs
                    } else {
                        now
                    }
                    if (now - restStart >= OCV_REST_HOLD_MS) {
                        next = current.copy(
                            stage = GuidedCalibrationStage.READY_TO_FINALIZE,
                            restStartedAtMs = restStart,
                        )
                        notifyUser = true
                    } else if (current.restStartedAtMs == 0L) {
                        next = current.copy(restStartedAtMs = restStart)
                    }
                }
            }
            else -> Unit
        }

        if (next != current) {
            saveGuidedCalibration(next)
            BatteryCareSummaryProvider.notifyChanged(appContext)
        }
        return notifyUser
    }

    fun finalizeGuidedCalibration(onResult: (RecalibrationResult) -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            try {
                val before = BatteryCareNode.readSnapshot(appContext)
                val fgOk = BatteryCareNode.triggerFuelGaugeReset()
                if (fgOk) Thread.sleep(2500L)
                val statsOk = executeBatteryStatsReset()
                val after = BatteryCareNode.readSnapshot(appContext)
                lastLiveSnapshot = after

                val now = System.currentTimeMillis()
                saveGuidedCalibration(
                    GuidedCalibrationProgress(
                        stage = GuidedCalibrationStage.COMPLETED,
                        lastCompletedAtMs = now,
                    ),
                )
                if (fgOk) prefs.edit().putLong(KEY_LAST_FG_RESET_MS, now).apply()
                if (statsOk) prefs.edit().putLong(KEY_LAST_STATS_RESET_MS, now).apply()
                BatteryCareSummaryProvider.notifyChanged(appContext)

                mainHandler.post {
                    onResult(
                        RecalibrationResult(
                            success = fgOk || statsOk,
                            before = before,
                            after = after,
                            detailCode = "fg=$fgOk,stats=$statsOk",
                        ),
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Finalize guided calibration failed", e)
                val snap = BatteryCareNode.readSnapshot(appContext)
                mainHandler.post { onResult(RecalibrationResult(false, snap, snap, e.message ?: "error")) }
            } finally {
                busy.set(false)
            }
        }
    }

    // ---- Persistence for Last Health & Charger Reports ----

    private fun saveLastHealthReport(report: HealthAuditReport) {
        prefs.edit()
            .putLong(KEY_HEALTH_TIME, report.timestampMs)
            .putInt(KEY_HEALTH_SCORE, report.score)
            .putString(KEY_HEALTH_GRADE, report.grade.name)
            .putInt(KEY_HEALTH_SOH, report.sohPct)
            .putInt(KEY_HEALTH_DESIGN_MAH, report.designCapacityMah)
            .putInt(KEY_HEALTH_FULL_MAH, report.fullCapacityMah)
            .putInt(KEY_HEALTH_ESR_ACTUAL, report.esrActualMohm)
            .putInt(KEY_HEALTH_ESR_NOMINAL, report.esrNominalMohm)
            .putInt(KEY_HEALTH_DYN_IMP, report.dynamicImpedanceMohm)
            .putInt(KEY_HEALTH_CYCLES, report.cycleCount)
            .putInt(KEY_HEALTH_AGE, report.battAgeLevel)
            .putInt(KEY_HEALTH_AUTH, report.authenticStatus)
            .putInt(KEY_HEALTH_CHIP_OK, report.chipOk)
            .putFloat(KEY_HEALTH_DRIFT, report.socDriftPct)
            .putString(KEY_HEALTH_ISSUES, report.issues.joinToString(",") { it.name })
            .apply()
    }

    fun loadLastHealthReport(): HealthAuditReport? {
        val ts = prefs.getLong(KEY_HEALTH_TIME, 0L)
        if (ts <= 0L) return null
        val grade = HealthGrade.entries.firstOrNull {
            it.name == prefs.getString(KEY_HEALTH_GRADE, null)
        } ?: HealthGrade.GOOD
        val issuesRaw = prefs.getString(KEY_HEALTH_ISSUES, "") ?: ""
        val issues = issuesRaw.split(",")
            .filter { it.isNotEmpty() }
            .mapNotNull { name -> HealthIssue.entries.firstOrNull { it.name == name } }
        return HealthAuditReport(
            timestampMs = ts,
            score = prefs.getInt(KEY_HEALTH_SCORE, 0),
            grade = grade,
            sohPct = prefs.getInt(KEY_HEALTH_SOH, -1),
            designCapacityMah = prefs.getInt(KEY_HEALTH_DESIGN_MAH, -1),
            fullCapacityMah = prefs.getInt(KEY_HEALTH_FULL_MAH, -1),
            esrActualMohm = prefs.getInt(KEY_HEALTH_ESR_ACTUAL, -1),
            esrNominalMohm = prefs.getInt(KEY_HEALTH_ESR_NOMINAL, -1),
            dynamicImpedanceMohm = prefs.getInt(KEY_HEALTH_DYN_IMP, -1),
            cycleCount = prefs.getInt(KEY_HEALTH_CYCLES, -1),
            battAgeLevel = prefs.getInt(KEY_HEALTH_AGE, -1),
            maxTempC = null,
            authenticStatus = prefs.getInt(KEY_HEALTH_AUTH, -1),
            chipOk = prefs.getInt(KEY_HEALTH_CHIP_OK, -1),
            socDriftPct = prefs.getFloat(KEY_HEALTH_DRIFT, 0f),
            issues = issues,
        )
    }

    private fun saveLastChargerReport(report: ChargerDiagnosticReport) {
        prefs.edit()
            .putLong(KEY_CHG_TIME, report.timestampMs)
            .putString(KEY_CHG_VERDICT, report.verdict.name)
            .putString(KEY_CHG_PROTOCOL, report.protocol)
            .putInt(KEY_CHG_AVG_MA, report.avgBatteryCurrentMa)
            .putFloat(KEY_CHG_AVG_W, report.avgBatteryPowerW)
            .putFloat(KEY_CHG_PEAK_W, report.peakBatteryPowerW)
            .putFloat(KEY_CHG_AVG_VBUS, report.avgUsbVoltageV)
            .putFloat(KEY_CHG_MIN_VBUS, report.minUsbVoltageV)
            .putInt(KEY_CHG_STABILITY, report.stabilityScore)
            .putInt(KEY_CHG_EFF, report.efficiencyPct)
            .putString(KEY_CHG_REASONS, report.reasons.joinToString(",") { it.name })
            .apply()
    }

    fun loadLastChargerReport(): ChargerDiagnosticReport? {
        val ts = prefs.getLong(KEY_CHG_TIME, 0L)
        if (ts <= 0L) return null
        val verdict = FakeChargeVerdict.entries.firstOrNull {
            it.name == prefs.getString(KEY_CHG_VERDICT, null)
        } ?: FakeChargeVerdict.NORMAL_HEALTHY
        val reasonsRaw = prefs.getString(KEY_CHG_REASONS, "") ?: ""
        val reasons = reasonsRaw.split(",")
            .filter { it.isNotEmpty() }
            .mapNotNull { name -> FakeChargeReason.entries.firstOrNull { it.name == name } }
        return ChargerDiagnosticReport(
            timestampMs = ts,
            verdict = verdict,
            protocol = prefs.getString(KEY_CHG_PROTOCOL, "") ?: "",
            avgBatteryCurrentMa = prefs.getInt(KEY_CHG_AVG_MA, 0),
            minBatteryCurrentMa = 0,
            maxBatteryCurrentMa = 0,
            avgBatteryPowerW = prefs.getFloat(KEY_CHG_AVG_W, 0f),
            peakBatteryPowerW = prefs.getFloat(KEY_CHG_PEAK_W, 0f),
            avgUsbVoltageV = prefs.getFloat(KEY_CHG_AVG_VBUS, 0f),
            minUsbVoltageV = prefs.getFloat(KEY_CHG_MIN_VBUS, 0f),
            avgUsbPowerW = 0f,
            settledIclMa = -1,
            maxIclMa = -1,
            stabilityScore = prefs.getInt(KEY_CHG_STABILITY, 100),
            efficiencyPct = prefs.getInt(KEY_CHG_EFF, -1),
            reasons = reasons,
        )
    }

    fun clearDiagnosticHistory() {
        prefs.edit()
            .remove(KEY_HEALTH_TIME)
            .remove(KEY_CHG_TIME)
            .remove(KEY_LAST_FG_RESET_MS)
            .remove(KEY_LAST_STATS_RESET_MS)
            .remove(KEY_LAST_CHARGER_RECAL_MS)
            .apply()
        activeFakeChargeAlert = null
        BatteryCareSummaryProvider.notifyChanged(appContext)
    }

    fun getLastFgResetTimeMs(): Long = prefs.getLong(KEY_LAST_FG_RESET_MS, 0L)
    fun getLastStatsResetTimeMs(): Long = prefs.getLong(KEY_LAST_STATS_RESET_MS, 0L)
    fun getLastChargerRecalTimeMs(): Long = prefs.getLong(KEY_LAST_CHARGER_RECAL_MS, 0L)

    private fun saveGuidedCalibration(p: GuidedCalibrationProgress) {
        prefs.edit()
            .putString(KEY_CAL_STAGE, p.stage.name)
            .putLong(KEY_CAL_STARTED_MS, p.startedAtMs)
            .putLong(KEY_CAL_SAT_START_MS, p.saturationStartedAtMs)
            .putLong(KEY_CAL_REST_START_MS, p.restStartedAtMs)
            .putLong(KEY_CAL_COMPLETED_MS, p.lastCompletedAtMs)
            .apply()
    }

    companion object {
        private const val TAG = "XiaomiParts.BattCare"
        private const val PREFS_NAME = "battery_care_prefs"

        private const val KEY_FAKE_CHARGE_GUARD = "fake_charge_guard_enabled"
        private const val KEY_CHARGER_RESET_IN_PROGRESS = "charger_reset_in_progress"
        private const val KEY_LAST_FG_RESET_MS = "last_fg_reset_ms"
        private const val KEY_LAST_STATS_RESET_MS = "last_stats_reset_ms"
        private const val KEY_LAST_CHARGER_RECAL_MS = "last_charger_recal_ms"

        private const val KEY_HEALTH_TIME = "health_time"
        private const val KEY_HEALTH_SCORE = "health_score"
        private const val KEY_HEALTH_GRADE = "health_grade"
        private const val KEY_HEALTH_SOH = "health_soh"
        private const val KEY_HEALTH_DESIGN_MAH = "health_design_mah"
        private const val KEY_HEALTH_FULL_MAH = "health_full_mah"
        private const val KEY_HEALTH_ESR_ACTUAL = "health_esr_actual"
        private const val KEY_HEALTH_ESR_NOMINAL = "health_esr_nominal"
        private const val KEY_HEALTH_DYN_IMP = "health_dyn_imp"
        private const val KEY_HEALTH_CYCLES = "health_cycles"
        private const val KEY_HEALTH_AGE = "health_age"
        private const val KEY_HEALTH_AUTH = "health_auth"
        private const val KEY_HEALTH_CHIP_OK = "health_chip_ok"
        private const val KEY_HEALTH_DRIFT = "health_drift"
        private const val KEY_HEALTH_ISSUES = "health_issues"

        private const val KEY_CHG_TIME = "chg_time"
        private const val KEY_CHG_VERDICT = "chg_verdict"
        private const val KEY_CHG_PROTOCOL = "chg_protocol"
        private const val KEY_CHG_AVG_MA = "chg_avg_ma"
        private const val KEY_CHG_AVG_W = "chg_avg_w"
        private const val KEY_CHG_PEAK_W = "chg_peak_w"
        private const val KEY_CHG_AVG_VBUS = "chg_avg_vbus"
        private const val KEY_CHG_MIN_VBUS = "chg_min_vbus"
        private const val KEY_CHG_STABILITY = "chg_stability"
        private const val KEY_CHG_EFF = "chg_eff"
        private const val KEY_CHG_REASONS = "chg_reasons"

        private const val KEY_CAL_STAGE = "cal_stage"
        private const val KEY_CAL_STARTED_MS = "cal_started_ms"
        private const val KEY_CAL_SAT_START_MS = "cal_sat_start_ms"
        private const val KEY_CAL_REST_START_MS = "cal_rest_start_ms"
        private const val KEY_CAL_COMPLETED_MS = "cal_completed_ms"

        const val SATURATION_HOLD_MS = 5 * 60 * 1000L // 5 min at 100% + low termination current
        const val OCV_REST_HOLD_MS = 2 * 60 * 1000L // 2 min unplugged rest for accurate S7 OCV

        @Volatile
        private var instance: BatteryCareManager? = null

        fun getInstance(context: Context): BatteryCareManager =
            instance ?: synchronized(this) {
                instance ?: BatteryCareManager(context).also { instance = it }
            }
    }
}
