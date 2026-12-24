/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.batterycare

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import org.lineageos.settings.utils.SysfsUtils

/**
 * Kernel-agnostic low-level hardware interface for sm6250 / miatoll battery, QGauge fuel gauge,
 * SMB5 main charger, SMB1398 charge pump, and Maxim DS28E16 verification nodes.
 */
object BatteryCareNode {
    private const val TAG = "XiaomiParts.BattNode"

    private const val POWER_SUPPLY_ROOT = "/sys/class/power_supply"
    private const val QCOM_BATTERY_DIR = "/sys/class/qcom-battery"

    private val PREFERRED_BATTERY_NAMES = arrayOf("battery", "Battery", "BAT0", "main_battery")
    private val PREFERRED_BMS_NAMES = arrayOf(
        "bms", "fg", "fuel_gauge", "max170xx_battery", "bq27xxx-battery",
    )
    private val PREFERRED_USB_NAMES = arrayOf("usb", "pc_port", "main", "ac", "dc")
    private val PREFERRED_CP_NAMES = arrayOf(
        "charge_pump_master", "cp_master", "charge_pump", "cp_slave", "parallel",
    )
    private val PREFERRED_VERIFY_NAMES = arrayOf("batt_verify", "xiaomi_verify", "battery_verify")

    /**
     * Calibrated Li-Po 4.40V / 4.45V Open-Circuit Voltage (mV) -> State-of-Charge (%) curve
     * matching typical Xiaomi sm6250 (miatoll) 5020 mAh high-voltage Li-Po cells.
     * Used strictly as an independent hardware sanity reference alongside QG BMS SOC.
     */
    private val OCV_MV_TABLE = intArrayOf(
        3400, 3550, 3630, 3685, 3725, 3760, 3795, 3835,
        3880, 3930, 3985, 4050, 4120, 4200, 4290, 4370,
    )
    private val OCV_SOC_TABLE = floatArrayOf(
        0f, 3f, 7f, 12f, 18f, 25f, 33f, 42f,
        52f, 62f, 71f, 79f, 86f, 92f, 97f, 100f,
    )

    private val discoveryLock = Any()

    @Volatile
    private var discovered = false
    private var batteryDirs: List<File> = emptyList()
    private var bmsDirs: List<File> = emptyList()
    private var usbDirs: List<File> = emptyList()
    private var cpDirs: List<File> = emptyList()
    private var verifyDirs: List<File> = emptyList()

    @Volatile
    private var cachedCaps: BatteryHardwareCapabilities? = null

    /**
     * Normalized battery current sign multiplier:
     *   +1 => raw positive means charging (Linux standard)
     *   -1 => raw negative means charging (Qualcomm QTI QG/FG convention)
     *    0 => not yet determined
     */
    @Volatile
    private var currentSignMultiplier: Int = 0

    /** 1 = kernel reports uA; 1000 = kernel reports mA. */
    @Volatile
    private var currentUnitMultiplier: Int = 1

    fun probe(force: Boolean = false): BatteryHardwareCapabilities {
        if (!force) {
            cachedCaps?.let { return it }
        }
        ensureDiscovered(force)

        val caps = BatteryHardwareCapabilities(
            hasFgReset = findWritableNode(bmsDirs, "fg_reset") != null,
            hasChargeFullWrite = findWritableNode(bmsDirs, "charge_full") != null,
            hasApsdRerun = findWritableNode(usbDirs, "apsd_rerun") != null,
            hasRerunAicl = findWritableNode(batteryDirs, "rerun_aicl") != null,
            hasInputSuspend = findWritableNode(batteryDirs, "input_suspend") != null,
            hasChargingEnabled = findWritableNode(
                batteryDirs,
                "battery_charging_enabled",
                "charging_enabled",
            ) != null,
            hasBmsOcv = findReadableNode(bmsDirs + batteryDirs, "voltage_ocv") != null,
            hasEsr = findReadableNode(
                bmsDirs + batteryDirs,
                "esr_actual",
                "resistance_now",
                "resistance",
            ) != null,
            hasVerifyChip = findReadableNode(verifyDirs + bmsDirs, "authentic") != null,
            batteryDir = batteryDirs.firstOrNull()?.absolutePath,
            bmsDir = bmsDirs.firstOrNull()?.absolutePath,
            usbDir = usbDirs.firstOrNull()?.absolutePath,
        )
        cachedCaps = caps
        Log.i(TAG, "Probed battery hardware capabilities: $caps")
        return caps
    }

    fun readSnapshot(context: Context): BatteryLiveSnapshot {
        ensureDiscovered(false)

        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val bm = context.getSystemService(BatteryManager::class.java)

        val intentPlugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val usbOnline = readAnyOnline(usbDirs)
        val isPlugged = usbOnline || intentPlugged != 0

        val inputSuspendedVal = readIntFromDirs(batteryDirs, "input_suspend")
        val isInputSuspended = inputSuspendedVal != null && inputSuspendedVal != 0

        val bypassActive = isPlugged && !isInputSuspended && isChargingDisabledByHardware()

        val rawStatusText = readStringFromDirs(batteryDirs, "status")
        var status = parseBatteryStatus(rawStatusText)
        if (status == BatteryManager.BATTERY_STATUS_UNKNOWN && intent != null) {
            status = intent.getIntExtra(
                BatteryManager.EXTRA_STATUS,
                BatteryManager.BATTERY_STATUS_UNKNOWN,
            )
        }

        val rawHealthText = readStringFromDirs(batteryDirs, "health")
        var health = parseBatteryHealth(rawHealthText)
        if (health == BatteryManager.BATTERY_HEALTH_UNKNOWN && intent != null) {
            health = intent.getIntExtra(
                BatteryManager.EXTRA_HEALTH,
                BatteryManager.BATTERY_HEALTH_UNKNOWN,
            )
        }

        // UI Capacity (0..100%)
        var uiCapacity = readIntFromDirs(batteryDirs, "capacity")
            ?: readIntFromDirs(bmsDirs, "capacity")
            ?: -1
        if (uiCapacity !in 0..100 && bm != null) {
            val propCap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (propCap in 0..100) uiCapacity = propCap
        }
        if (uiCapacity !in 0..100 && intent != null) {
            val lvl = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (lvl >= 0 && scale > 0) {
                uiCapacity = ((lvl * 100f) / scale).roundToInt().coerceIn(0, 100)
            }
        }

        // Raw BMS SOC (`capacity_raw` in centi-percent on QG, `real_capacity`, `cc_soc`)
        val rawCapPct = normalizeSubPercentSoc(
            readIntFromDirs(bmsDirs, "capacity_raw")
                ?: readIntFromDirs(batteryDirs, "capacity_raw"),
            uiCapacity,
        )
        val realCapPct = readIntFromDirs(bmsDirs, "real_capacity")
            ?.takeIf { it in 0..100 }
        val ccSocPct = normalizeSubPercentSoc(
            readIntFromDirs(bmsDirs, "cc_soc")
                ?: readIntFromDirs(batteryDirs, "cc_soc"),
            uiCapacity,
        )

        // Voltages (mV)
        var voltageUv = normalizeVoltageUv(
            readLongFromDirs(batteryDirs, "voltage_now")
                ?: readLongFromDirs(bmsDirs, "voltage_now"),
        )
        if (voltageUv <= 0 && intent != null) {
            val mv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
            if (mv > 0) voltageUv = mv * 1000L
        }
        val voltageMv = if (voltageUv > 0) (voltageUv / 1000L).toInt() else -1

        val voltageOcvUv = normalizeVoltageUv(
            readLongFromDirs(bmsDirs, "voltage_ocv")
                ?: readLongFromDirs(batteryDirs, "voltage_ocv"),
        )
        val voltageOcvMv = if (voltageOcvUv > 0) (voltageOcvUv / 1000L).toInt() else -1

        val voltageVphUv = normalizeVoltageUv(
            readLongFromDirs(usbDirs, "voltage_vph")
                ?: readLongFromDirs(batteryDirs, "voltage_vph")
                ?: readLongFromDirs(bmsDirs, "voltage_vph"),
        )
        val voltageVphMv = if (voltageVphUv > 0) (voltageVphUv / 1000L).toInt() else -1

        val voltageMaxUv = normalizeVoltageUv(
            readLongFromDirs(bmsDirs, "voltage_max", "voltage_max_design")
                ?: readLongFromDirs(batteryDirs, "voltage_max", "voltage_max_design"),
        )
        val voltageMaxMv = if (voltageMaxUv > 0) (voltageMaxUv / 1000L).toInt() else -1

        // Current unit calibration
        val fccMaxRaw = readLongFromDirs(batteryDirs, "constant_charge_current_max")
        val fccNowRaw = readLongFromDirs(batteryDirs, "constant_charge_current")
        val usbSettledRaw = readLongFromDirs(usbDirs, "input_current_settled")
        val usbMaxRaw = readLongFromDirs(usbDirs, "hw_current_max", "current_max")
        calibrateCurrentUnit(fccMaxRaw, fccNowRaw, usbMaxRaw ?: usbSettledRaw)

        val usbSettledMa = scaleCurrentUaToMa(usbSettledRaw) ?: -1
        val usbMaxMa = scaleCurrentUaToMa(usbMaxRaw) ?: -1

        // Live battery current (mA) + polarity calibration
        var rawCurrentNow = readLongFromDirs(batteryDirs, "current_now")
            ?: readLongFromDirs(bmsDirs, "current_now")
        if (rawCurrentNow == null && bm != null) {
            val propI = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            if (propI != Integer.MIN_VALUE) rawCurrentNow = propI.toLong()
        }
        var rawCurrentAvg = readLongFromDirs(bmsDirs, "current_avg")
            ?: readLongFromDirs(batteryDirs, "current_avg")
        if (rawCurrentAvg == null && bm != null) {
            val propAvg = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
            if (propAvg != Integer.MIN_VALUE) rawCurrentAvg = propAvg.toLong()
        }

        val currentNowMa: Int? = rawCurrentNow?.let { raw ->
            val scaledUa = raw * currentUnitMultiplier
            calibrateCurrentSign(
                scaledUa,
                status,
                isPlugged,
                bypassActive,
                if (usbMaxMa > 0) usbMaxMa * 1000L else -1L,
            )
            val sign = if (currentSignMultiplier != 0) currentSignMultiplier else 1
            ((scaledUa * sign) / 1000L).toInt()
        }
        val currentAvgMa: Int? = rawCurrentAvg?.let { raw ->
            val scaledUa = raw * currentUnitMultiplier
            val sign = if (currentSignMultiplier != 0) currentSignMultiplier else 1
            ((scaledUa * sign) / 1000L).toInt()
        }

        val batteryPowerMw: Int? = if (voltageMv > 0 && currentNowMa != null) {
            ((voltageMv.toLong() * currentNowMa.toLong()) / 1000L).toInt()
        } else {
            null
        }

        // OCV-derived SOC and drift calculation
        val effectiveOcvMv = when {
            voltageOcvMv in 3000..4600 -> voltageOcvMv
            voltageMv in 3000..4600 && currentNowMa != null && abs(currentNowMa) <= 350 -> voltageMv
            else -> -1
        }
        val ocvEstimatedPct = if (effectiveOcvMv > 0) {
            estimateSocFromOcvMv(effectiveOcvMv, voltageMaxMv)
        } else {
            null
        }
        val socDriftPct = computeSocDriftPct(
            uiCapacity = uiCapacity,
            rawCapPct = rawCapPct,
            ccSocPct = ccSocPct,
            ocvEstPct = ocvEstimatedPct,
            isPlugged = isPlugged,
            currentNowMa = currentNowMa,
        )

        // USB / Charger telemetry
        val realUsbType = readStringFromDirs(usbDirs, "real_type")
        val pdActive = readIntFromDirs(usbDirs, "pd_active") ?: 0
        val chargerProtocol = detectPowerSourceProtocol(isPlugged, intentPlugged, realUsbType, pdActive)

        var usbVoltageMv = -1
        var usbCurrentMa: Int? = null
        var usbPowerMw: Int? = null
        if (isPlugged) {
            val vbusUv = normalizeVoltageUv(readLongFromDirs(usbDirs, "voltage_now"))
            if (vbusUv > 0) usbVoltageMv = (vbusUv / 1000L).toInt()
            val rawUsbIn = readLongFromDirs(usbDirs, "input_current_now", "current_now")
                ?: readLongFromDirs(cpDirs, "input_current_now", "current_now")
            if (rawUsbIn != null) {
                usbCurrentMa = (abs(rawUsbIn * currentUnitMultiplier) / 1000L).toInt()
            }
            if (usbVoltageMv > 0 && usbCurrentMa != null) {
                usbPowerMw = ((usbVoltageMv.toLong() * usbCurrentMa.toLong()) / 1000L).toInt()
            }
        }

        val moistureDetected = readIntFromDirs(usbDirs, "moisture_detected") ?: -1
        val connectorHealth = cleanHardwareLabel(readStringFromDirs(usbDirs, "connector_health"))

        // Capacities & Health
        var designUah = normalizeCapacityUah(
            readLongFromDirs(batteryDirs, "charge_full_design")
                ?: readLongFromDirs(bmsDirs, "charge_full_design"),
        )
        if (designUah <= 0 && intent != null) {
            val d = intent.getIntExtra(BatteryManager.EXTRA_DESIGN_CAPACITY, -1)
            if (d > 0) designUah = normalizeCapacityUah(d.toLong())
        }
        var fullUah = normalizeCapacityUah(
            readLongFromDirs(batteryDirs, "charge_full")
                ?: readLongFromDirs(bmsDirs, "charge_full"),
        )
        if (fullUah <= 0 && intent != null) {
            val m = intent.getIntExtra(BatteryManager.EXTRA_MAXIMUM_CAPACITY, -1)
            if (m > 0) fullUah = normalizeCapacityUah(m.toLong())
        }
        var counterUah = normalizeCapacityUah(
            readLongFromDirs(batteryDirs, "charge_counter")
                ?: readLongFromDirs(bmsDirs, "charge_counter"),
        )
        if (counterUah <= 0 && bm != null) {
            val propCc = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            if (propCc > 0 && propCc != Long.MIN_VALUE) {
                counterUah = normalizeCapacityUah(propCc)
            }
        }

        val designMah = if (designUah > 0) (designUah / 1000L).toInt() else -1
        val fullMah = if (fullUah > 0) (fullUah / 1000L).toInt() else -1
        val counterMah = if (counterUah > 0) (counterUah / 1000L).toInt() else -1

        var sohPct = readIntFromDirs(bmsDirs, "soh")
            ?: readIntFromDirs(batteryDirs, "state_of_health", "health_index")
            ?: -1
        if (sohPct !in 1..100 && bm != null) {
            val propSoh = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATE_OF_HEALTH)
            if (propSoh in 1..100) sohPct = propSoh
        }
        if (sohPct !in 1..100 && fullMah > 0 && designMah > 0) {
            val ratio = ((fullMah * 100.0) / designMah).roundToInt()
            if (ratio > 0) sohPct = ratio.coerceAtMost(100)
        }

        var cycleCount = readIntFromDirs(batteryDirs, "cycle_count")
            ?: readIntFromDirs(bmsDirs, "cycle_count")
            ?: -1
        if (cycleCount < 0 && intent != null) {
            val ic = intent.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1)
            if (ic >= 0) cycleCount = ic
        }

        val battAgeLevel = (readIntFromDirs(bmsDirs, "batt_age_level")
            ?: readIntFromDirs(batteryDirs, "batt_age_level")
            ?: -1).let { if (it >= 0) it else -1 }

        val esrActualMohm = normalizeResistanceMohm(
            readLongFromDirs(bmsDirs, "esr_actual", "resistance_now", "resistance")
                ?: readLongFromDirs(batteryDirs, "esr_actual", "resistance_now", "resistance"),
        )
        val esrNominalMohm = normalizeResistanceMohm(
            readLongFromDirs(bmsDirs, "esr_nominal")
                ?: readLongFromDirs(batteryDirs, "esr_nominal"),
        )

        var tempTenths = normalizeTempTenthsC(
            readIntFromDirs(batteryDirs, "temp") ?: readIntFromDirs(bmsDirs, "temp"),
        )
        if (tempTenths == Int.MIN_VALUE && intent != null) {
            val it = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (it in -300..1200) tempTenths = it
        }
        val chargerTempTenths = normalizeTempTenthsC(
            readIntFromDirs(batteryDirs, "charger_temp")
                ?: readIntFromDirs(usbDirs, "temp")
                ?: readIntFromDirs(cpDirs, "die_temp", "temp"),
        )
        val systemTempLevel = readIntFromDirs(
            batteryDirs,
            "system_temp_level",
            "charge_control_limit",
        ) ?: -1
        val dieHealth = cleanHardwareLabel(readStringFromDirs(batteryDirs, "die_health"))
        val skinHealth = cleanHardwareLabel(
            readStringFromDirs(batteryDirs, "skin_health")
                ?: readStringFromDirs(usbDirs, "skin_health"),
        )

        val authenticStatus = readIntFromDirs(verifyDirs, "authentic")
            ?: readIntFromDirs(bmsDirs, "authentic")
            ?: readIntFromDirs(batteryDirs, "authentic")
            ?: -1
        val chipOk = readIntFromDirs(verifyDirs, "chip_ok")
            ?: readIntFromDirs(bmsDirs, "chip_ok")
            ?: -1

        val batteryModel = cleanHardwareLabel(
            readStringFromDirs(bmsDirs, "battery_type", "model_name")
                ?: readStringFromDirs(batteryDirs, "model_name", "battery_type"),
        )

        return BatteryLiveSnapshot(
            status = status,
            health = health,
            isPlugged = isPlugged,
            isBypassActive = bypassActive,
            isInputSuspended = isInputSuspended,
            uiCapacityPct = uiCapacity,
            rawCapacityPct = rawCapPct,
            realCapacityPct = realCapPct,
            ccSocPct = ccSocPct,
            ocvEstimatedPct = ocvEstimatedPct,
            socDriftPct = socDriftPct,
            voltageMv = voltageMv,
            voltageOcvMv = voltageOcvMv,
            voltageVphMv = voltageVphMv,
            voltageMaxMv = voltageMaxMv,
            currentNowMa = currentNowMa,
            currentAvgMa = currentAvgMa,
            batteryPowerMw = batteryPowerMw,
            chargerProtocol = chargerProtocol,
            realUsbType = realUsbType,
            usbVoltageMv = usbVoltageMv,
            usbCurrentMa = usbCurrentMa,
            usbSettledCurrentMa = usbSettledMa,
            usbMaxCurrentMa = usbMaxMa,
            usbPowerMw = usbPowerMw,
            pdActive = pdActive,
            moistureDetected = moistureDetected,
            connectorHealth = connectorHealth,
            sohPct = sohPct,
            designCapacityMah = designMah,
            fullCapacityMah = fullMah,
            chargeCounterMah = counterMah,
            cycleCount = cycleCount,
            battAgeLevel = battAgeLevel,
            esrActualMohm = esrActualMohm,
            esrNominalMohm = esrNominalMohm,
            tempTenthsC = tempTenths,
            chargerTempTenthsC = chargerTempTenths,
            systemTempLevel = systemTempLevel,
            dieHealth = dieHealth,
            skinHealth = skinHealth,
            authenticStatus = authenticStatus,
            chipOk = chipOk,
            batteryModel = batteryModel,
        )
    }

    // ---- Hardware Calibration & Charger Recalibration Writers ----

    /**
     * Triggers Qualcomm QG hardware fuel-gauge reset (`qg_reset` in `qpnp-qg.c`):
     * holds/releases QG master to clear stale FIFOs, runs hardware S7 PON OCV sampling,
     * clears stale learned SOC data, and forces immediate SOC recomputation.
     */
    fun triggerFuelGaugeReset(): Boolean {
        ensureDiscovered(false)
        val path = findWritableNode(bmsDirs, "fg_reset") ?: return false
        Log.i(TAG, "Triggering hardware fuel-gauge reset via $path")
        return SysfsUtils.writeLine(path, "1")
    }

    /**
     * Resets QG SDAM learned full capacity (`bms/charge_full`) toward design capacity.
     * Kernel enforces `0 < val <= cl->nom_cap_uah`; if DTS nominal capacity is slightly
     * below `charge_full_design`, gracefully steps down to the highest accepted value.
     */
    fun resetLearnedCapacityToDesign(designCapMah: Int): Boolean {
        ensureDiscovered(false)
        if (designCapMah !in 1000..15000) return false
        val path = findWritableNode(bmsDirs, "charge_full") ?: return false
        val baseUah = designCapMah.toLong() * 1000L
        val candidates = longArrayOf(
            baseUah,
            (baseUah * 98L) / 100L,
            (baseUah * 95L) / 100L,
            (baseUah * 92L) / 100L,
        )
        for (uah in candidates) {
            if (SysfsUtils.writeLine(path, uah.toString())) {
                Log.i(TAG, "Reset learned charge_full to ${uah}uAh via $path")
                return true
            }
        }
        return false
    }

    /**
     * Re-runs SMB5 Automatic Power Source Detection (`usb/apsd_rerun`), re-negotiating
     * BC1.2 / DCP / HVDCP / Quick Charge charger classification.
     */
    fun triggerApsdRerun(): Boolean {
        ensureDiscovered(false)
        val path = findWritableNode(usbDirs, "apsd_rerun") ?: return false
        Log.i(TAG, "Triggering APSD rerun via $path")
        return SysfsUtils.writeLine(path, "1")
    }

    /**
     * Re-runs SMB5 Automatic Input Current Limit (`battery/rerun_aicl`), probing the
     * adapter and cable to settle at the highest stable input current without voltage collapse.
     */
    fun triggerAiclRerun(): Boolean {
        ensureDiscovered(false)
        val path = findWritableNode(batteryDirs, "rerun_aicl") ?: return false
        Log.i(TAG, "Triggering AICL rerun via $path")
        return SysfsUtils.writeLine(path, "1")
    }

    /**
     * Controls SMB5 USB input suspend (`battery/input_suspend`: 1 = suspended, 0 = active).
     */
    fun setInputSuspend(suspended: Boolean): Boolean {
        ensureDiscovered(false)
        val path = findWritableNode(batteryDirs, "input_suspend") ?: return false
        return SysfsUtils.writeLine(path, if (suspended) "1" else "0")
    }

    /**
     * Controls battery charging enable node (`battery_charging_enabled` or `charging_enabled`).
     */
    fun setChargingEnabled(enabled: Boolean): Boolean {
        ensureDiscovered(false)
        val path = findWritableNode(
            batteryDirs,
            "battery_charging_enabled",
            "charging_enabled",
        ) ?: return false
        return SysfsUtils.writeLine(path, if (enabled) "1" else "0")
    }

    // ---- OCV & Drift Math ----

    fun estimateSocFromOcvMv(ocvMv: Int, maxVoltageMv: Int = -1): Float {
        // Scale curve slightly if cell float voltage differs from standard 4400 mV
        val topMv = if (maxVoltageMv in 4200..4500) maxVoltageMv - 30 else 4370
        val scale = (topMv - 3400f) / (4370f - 3400f)
        val normalizedMv = 3400f + ((ocvMv - 3400f) / scale.coerceIn(0.85f, 1.15f))

        if (normalizedMv <= OCV_MV_TABLE.first()) return 0f
        if (normalizedMv >= OCV_MV_TABLE.last()) return 100f

        for (i in 0 until OCV_MV_TABLE.size - 1) {
            val v0 = OCV_MV_TABLE[i].toFloat()
            val v1 = OCV_MV_TABLE[i + 1].toFloat()
            if (normalizedMv in v0..v1) {
                val frac = (normalizedMv - v0) / (v1 - v0)
                return (OCV_SOC_TABLE[i] + frac * (OCV_SOC_TABLE[i + 1] - OCV_SOC_TABLE[i]))
                    .coerceIn(0f, 100f)
            }
        }
        return 100f
    }

    private fun computeSocDriftPct(
        uiCapacity: Int,
        rawCapPct: Float?,
        ccSocPct: Float?,
        ocvEstPct: Float?,
        isPlugged: Boolean,
        currentNowMa: Int?,
    ): Float {
        if (uiCapacity !in 0..100) return 0f
        var maxDrift = 0f
        if (rawCapPct != null) {
            maxDrift = maxOf(maxDrift, abs(uiCapacity - rawCapPct))
        }
        if (ccSocPct != null) {
            maxDrift = maxOf(maxDrift, abs(uiCapacity - ccSocPct))
        }
        // Only count OCV drift when cell is reasonably close to rest (or BMS provides real OCV)
        if (ocvEstPct != null && (!isPlugged || (currentNowMa != null && abs(currentNowMa) <= 600))) {
            val ocvDelta = abs(uiCapacity - ocvEstPct)
            // Apply a 3% deadband for normal Li-Po flat mid-curve hysteresis
            if (ocvDelta > 3f) {
                maxDrift = maxOf(maxDrift, ocvDelta - 3f)
            }
        }
        return maxDrift
    }

    // ---- Internal Discovery & Normalization ----

    private fun ensureDiscovered(force: Boolean) {
        if (discovered && !force) return
        synchronized(discoveryLock) {
            if (discovered && !force) return
            val batterySet = LinkedHashSet<File>()
            val bmsSet = LinkedHashSet<File>()
            val usbSet = LinkedHashSet<File>()
            val cpSet = LinkedHashSet<File>()
            val verifySet = LinkedHashSet<File>()

            val root = File(POWER_SUPPLY_ROOT)
            addIfDir(root, PREFERRED_BATTERY_NAMES, batterySet)
            addIfDir(root, PREFERRED_BMS_NAMES, bmsSet)
            addIfDir(root, PREFERRED_USB_NAMES, usbSet)
            addIfDir(root, PREFERRED_CP_NAMES, cpSet)
            addIfDir(root, PREFERRED_VERIFY_NAMES, verifySet)

            root.listFiles()?.forEach { dir ->
                if (!dir.isDirectory) return@forEach
                val scope = SysfsUtils.readLine(File(dir, "scope").absolutePath)
                if ("Device".equals(scope, ignoreCase = true)) return@forEach
                val type = SysfsUtils.readLine(File(dir, "type").absolutePath)
                    ?.uppercase(Locale.US) ?: return@forEach
                when {
                    type == "BATTERY" -> batterySet.add(dir)
                    type == "BMS" -> bmsSet.add(dir)
                    type.startsWith("USB") || type == "MAINS" || type == "UPS" ||
                        type == "WIRELESS" -> usbSet.add(dir)
                    type == "CHARGE_PUMP" || type == "PARALLEL" -> cpSet.add(dir)
                }
            }

            val qcomBatt = File(QCOM_BATTERY_DIR)
            if (qcomBatt.isDirectory) batterySet.add(qcomBatt)

            batteryDirs = batterySet.toList()
            bmsDirs = bmsSet.toList()
            usbDirs = usbSet.toList()
            cpDirs = cpSet.toList()
            verifyDirs = verifySet.toList()

            if (bmsDirs.isNotEmpty() && currentSignMultiplier == 0) {
                currentSignMultiplier = -1
            }
            discovered = true
        }
    }

    private fun addIfDir(root: File, names: Array<String>, target: MutableSet<File>) {
        for (name in names) {
            val f = File(root, name)
            if (f.isDirectory) target.add(f)
        }
    }

    private fun findReadableNode(dirs: List<File>, vararg names: String): String? {
        for (dir in dirs) {
            for (name in names) {
                val p = File(dir, name).absolutePath
                if (SysfsUtils.isNodeReadable(p)) return p
            }
        }
        return null
    }

    private fun findWritableNode(dirs: List<File>, vararg names: String): String? {
        for (dir in dirs) {
            for (name in names) {
                val p = File(dir, name).absolutePath
                if (SysfsUtils.isNodeWritable(p)) return p
            }
        }
        return null
    }

    private fun readStringFromDirs(dirs: List<File>, vararg names: String): String? {
        for (dir in dirs) {
            for (name in names) {
                val value = SysfsUtils.readLine(File(dir, name).absolutePath)
                if (!value.isNullOrEmpty()) return value
            }
        }
        return null
    }

    private fun readIntFromDirs(dirs: List<File>, vararg names: String): Int? {
        for (dir in dirs) {
            for (name in names) {
                val v = SysfsUtils.readLine(File(dir, name).absolutePath)?.toIntOrNull()
                if (v != null) return v
            }
        }
        return null
    }

    private fun readLongFromDirs(dirs: List<File>, vararg names: String): Long? {
        for (dir in dirs) {
            for (name in names) {
                val v = SysfsUtils.readLine(File(dir, name).absolutePath)?.toLongOrNull()
                if (v != null) return v
            }
        }
        return null
    }

    private fun readAnyOnline(dirs: List<File>): Boolean {
        for (dir in dirs) {
            val online = SysfsUtils.readLine(File(dir, "online").absolutePath)?.toIntOrNull()
            if (online != null && online > 0) return true
        }
        return false
    }

    private fun isChargingDisabledByHardware(): Boolean {
        val enabled = readIntFromDirs(batteryDirs, "battery_charging_enabled", "charging_enabled")
        if (enabled != null) return enabled == 0
        val disabled = readIntFromDirs(batteryDirs, "charge_disable", "bypass_charging", "charge_bypass")
        if (disabled != null) return disabled != 0
        return false
    }

    private fun calibrateCurrentUnit(fccMax: Long?, fccNow: Long?, usbRef: Long?) {
        val ref = listOfNotNull(fccMax, fccNow, usbRef).firstOrNull { it > 0L } ?: return
        currentUnitMultiplier = if (ref < 25_000L) 1000 else 1
    }

    private fun calibrateCurrentSign(
        rawScaledUa: Long,
        status: Int,
        isPlugged: Boolean,
        bypassActive: Boolean,
        usbCurrentMaxUa: Long,
    ) {
        val absUa = abs(rawScaledUa)
        if (status == BatteryManager.BATTERY_STATUS_DISCHARGING && !isPlugged && absUa >= 20_000L) {
            currentSignMultiplier = if (rawScaledUa > 0L) -1 else 1
        } else if (currentSignMultiplier == 0 &&
            status == BatteryManager.BATTERY_STATUS_CHARGING &&
            isPlugged && !bypassActive &&
            usbCurrentMaxUa >= 1_000_000L && absUa >= 300_000L
        ) {
            currentSignMultiplier = if (rawScaledUa < 0L) -1 else 1
        }
    }

    private fun scaleCurrentUaToMa(raw: Long?): Int? {
        if (raw == null || raw < 0L) return null
        return ((raw * currentUnitMultiplier) / 1000L).toInt()
    }

    private fun normalizeVoltageUv(raw: Long?): Long {
        if (raw == null || raw <= 0L) return -1L
        return when {
            raw in 1000L..25_000L -> raw * 1000L
            raw > 100_000L -> raw
            else -> -1L
        }
    }

    private fun normalizeCapacityUah(raw: Long?): Long {
        if (raw == null || raw <= 0L) return -1L
        return when {
            raw in 500L..30_000L -> raw * 1000L
            raw >= 100_000L -> raw
            else -> -1L
        }
    }

    private fun normalizeResistanceMohm(raw: Long?): Int {
        if (raw == null || raw <= 0L) return -1
        return when {
            raw >= 5000L -> (raw / 1000L).toInt()
            else -> raw.toInt()
        }
    }

    private fun normalizeTempTenthsC(raw: Int?): Int {
        if (raw == null) return Int.MIN_VALUE
        return when {
            raw in -300..1200 -> raw
            raw in -30000..120000 && abs(raw) > 1200 -> raw / 100
            else -> Int.MIN_VALUE
        }
    }

    /**
     * Normalizes kernel sub-percent SOC nodes (`capacity_raw` / `cc_soc`):
     * Qualcomm QG exposes 0..10000 (centi-percent); some kernels expose 0..1000 or 0..100.
     */
    private fun normalizeSubPercentSoc(raw: Int?, uiCapacity: Int): Float? {
        if (raw == null || raw < 0 || raw > 10000) return null
        if (raw > 1000) return (raw / 100f).coerceIn(0f, 100f)
        if (raw > 100) {
            val asCenti = raw / 100f
            val asTenth = raw / 10f
            return if (uiCapacity in 0..100 && abs(asTenth - uiCapacity) < abs(asCenti - uiCapacity)) {
                asTenth.coerceIn(0f, 100f)
            } else {
                asCenti.coerceIn(0f, 100f)
            }
        }
        // Raw in 0..100: if UI is >= 5%, raw is already integer percent; if UI <= 1%, could be centi-percent
        return if (uiCapacity in 0..1 && raw > 15) {
            (raw / 100f).coerceIn(0f, 100f)
        } else {
            raw.toFloat().coerceIn(0f, 100f)
        }
    }

    private fun detectPowerSourceProtocol(
        isPlugged: Boolean,
        intentPlugged: Int,
        realType: String?,
        pdActive: Int,
    ): String? {
        if (!isPlugged) return null
        val quickChargeType = readIntFromDirs(usbDirs, "quick_charge_type") ?: 0
        val hvdcp3Type = readIntFromDirs(usbDirs, "hvdcp3_type") ?: 0

        if (pdActive == 2) {
            return if (quickChargeType == 3) "USB PD PPS (Turbo)" else "USB PD (PPS)"
        }
        if (pdActive == 1 || "USB_PD".equals(realType, ignoreCase = true)) {
            return if (quickChargeType == 3) "USB PD (Turbo)" else "USB PD"
        }
        return when (realType?.uppercase(Locale.US)) {
            "USB_HVDCP_3P5" -> "Quick Charge 3.5"
            "USB_HVDCP_3" -> when (hvdcp3Type) {
                2 -> "Quick Charge 3.0 (27W)"
                1 -> "Quick Charge 3.0 (18W)"
                else -> "Quick Charge 3.0"
            }
            "USB_HVDCP" -> "Quick Charge 2.0 (HVDCP)"
            "USB_DCP" -> "AC Adapter (DCP)"
            "USB_CDP" -> "USB (CDP)"
            "USB" -> "USB (SDP)"
            "USB_C", "USB_PD_DRP" -> "USB-C"
            "USB_FLOAT" -> "USB (Floating)"
            "WIRELESS" -> "Wireless"
            else -> when {
                (intentPlugged and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> "AC Adapter"
                (intentPlugged and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> "USB"
                (intentPlugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> "Wireless"
                else -> realType ?: "USB"
            }
        }
    }

    private fun parseBatteryStatus(raw: String?): Int = when (raw?.trim()?.lowercase(Locale.US)) {
        "charging" -> BatteryManager.BATTERY_STATUS_CHARGING
        "discharging" -> BatteryManager.BATTERY_STATUS_DISCHARGING
        "not charging" -> BatteryManager.BATTERY_STATUS_NOT_CHARGING
        "full" -> BatteryManager.BATTERY_STATUS_FULL
        else -> BatteryManager.BATTERY_STATUS_UNKNOWN
    }

    private fun parseBatteryHealth(raw: String?): Int = when (raw?.trim()?.lowercase(Locale.US)) {
        "good" -> BatteryManager.BATTERY_HEALTH_GOOD
        "overheat" -> BatteryManager.BATTERY_HEALTH_OVERHEAT
        "dead" -> BatteryManager.BATTERY_HEALTH_DEAD
        "over voltage" -> BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE
        "cold" -> BatteryManager.BATTERY_HEALTH_COLD
        "unspecified failure" -> BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE
        else -> BatteryManager.BATTERY_HEALTH_UNKNOWN
    }

    private fun cleanHardwareLabel(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.equals("unknown", ignoreCase = true) ||
            trimmed.equals("none", ignoreCase = true) || trimmed == "N/A"
        ) {
            return null
        }
        return trimmed
    }
}
