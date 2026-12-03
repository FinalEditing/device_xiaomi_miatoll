/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.haptics

import android.util.Log
import java.io.File
import org.lineageos.settings.utils.SysfsUtils

/**
 * Low-level hardware sysfs interface for miatoll LRA haptic drivers (Awinic AW8624 & TI DRV2624).
 *
 * SAFETY: Never reads `f0` or `lra_resistance` automatically during passive UI refresh,
 * because reading those kernel attributes actively pulses the LRA motor.
 */
object HapticsNode {
    private const val TAG = "XiaomiParts.HapticsNode"

    const val ULEVEL_MIN = 0
    const val ULEVEL_MAX = 128
    const val ULEVEL_DEFAULT = 128

    const val GAIN_MIN = 32
    const val GAIN_NOMINAL = 128 // 0x80
    const val GAIN_MAX = 255 // 0xFF

    const val BRAKE_MIN = 0
    const val BRAKE_MAX = 7
    const val BRAKE_DEFAULT = 3

    const val CONT_DRV_MIN = 40
    const val CONT_DRV_MAX = 127
    const val CONT_DRV_DEFAULT = 100
    const val CONT_DRV_OV_DEFAULT = 105

    private const val PRIMARY_I2C_DIR = "/sys/devices/platform/soc/890000.i2c/i2c-1/1-005a"
    private const val AW8624_DRIVER_DIR = "/sys/bus/i2c/drivers/aw8624_haptic"
    private const val DRV2624_DRIVER_DIR = "/sys/bus/i2c/drivers/drv2624"
    private const val OSC_CALI_FW_PATH = "/vendor/firmware/osc_rtp_24K_5s.bin"

    private val INT_REGEX = Regex("""-?\d+""")
    private val HEX_OR_DEC_REGEX = Regex("""0[xX][0-9a-fA-F]+|\d+""")

    @Volatile
    private var cachedCaps: HapticsCapabilities? = null

    fun probe(force: Boolean = false): HapticsCapabilities {
        if (!force) {
            cachedCaps?.let { return it }
        }

        val dir = resolveBaseDir()
        if (dir == null) {
            val empty = HapticsCapabilities()
            cachedCaps = empty
            return empty
        }

        val basePath = dir.absolutePath
        val hasUlevel = SysfsUtils.isNodeWritable("$basePath/ulevel")
        val hasGain = SysfsUtils.isNodeWritable("$basePath/gain")
        val hasVbatComp = SysfsUtils.isNodeWritable("$basePath/ram_vbat_comp")
        val hasBrake = SysfsUtils.isNodeWritable("$basePath/cont_num_brk")
        val hasContDrv = SysfsUtils.isNodeWritable("$basePath/cont_drv")
        val hasCali = SysfsUtils.isNodeWritable("$basePath/cali")
        val hasOscCali = SysfsUtils.isNodeWritable("$basePath/osc_cali") &&
            File(OSC_CALI_FW_PATH).exists()
        val hasVbatMonitor = SysfsUtils.isNodeReadable("$basePath/vbat_monitor")
        val hasLraResistance = SysfsUtils.isNodeReadable("$basePath/lra_resistance")
        val hasRecover = SysfsUtils.isNodeReadable("$basePath/recover")

        val chip = detectChip(basePath, hasVbatComp || hasBrake || hasContDrv || hasVbatMonitor)

        val caps = HapticsCapabilities(
            chip = chip,
            basePath = basePath,
            hasUlevel = hasUlevel,
            hasGain = hasGain,
            hasVbatComp = hasVbatComp,
            hasBrake = hasBrake,
            hasContDrv = hasContDrv,
            hasCali = hasCali,
            hasOscCali = hasOscCali,
            hasVbatMonitor = hasVbatMonitor,
            hasLraResistance = hasLraResistance,
            hasRecover = hasRecover,
        )
        cachedCaps = caps
        Log.i(TAG, "Probed haptics hardware: $caps")
        return caps
    }

    private fun resolveBaseDir(): File? {
        val primary = File(PRIMARY_I2C_DIR)
        if (primary.isDirectory && hasAnyHapticNode(primary)) {
            return primary
        }
        for (driverPath in arrayOf(AW8624_DRIVER_DIR, DRV2624_DRIVER_DIR)) {
            val driverDir = File(driverPath)
            val entries = driverDir.listFiles() ?: continue
            for (child in entries) {
                if (child.isDirectory && child.name.contains('-') && hasAnyHapticNode(child)) {
                    return try {
                        child.canonicalFile
                    } catch (_: Exception) {
                        child
                    }
                }
            }
        }
        return null
    }

    private fun hasAnyHapticNode(dir: File): Boolean =
        File(dir, "ulevel").exists() ||
            File(dir, "gain").exists() ||
            File(dir, "cali").exists() ||
            File(dir, "NAME").exists()

    private fun detectChip(basePath: String, hasAw8624Nodes: Boolean): HapticsChip {
        if (hasAw8624Nodes) {
            return HapticsChip.AW8624
        }
        val drvName = SysfsUtils.readLine("$basePath/NAME")?.lowercase()
        if (drvName != null && drvName.contains("drv2624")) {
            return HapticsChip.DRV2624
        }
        if (File("$basePath/cali_save").exists() || File("$basePath/Reg_wr").exists()) {
            return HapticsChip.DRV2624
        }
        val modalias = SysfsUtils.readLine("$basePath/modalias")?.lowercase()
        if (modalias != null) {
            if (modalias.contains("aw8624")) return HapticsChip.AW8624
            if (modalias.contains("drv2624")) return HapticsChip.DRV2624
        }
        return HapticsChip.GENERIC_HAL_ONLY
    }

    // ---- Master Hardware Gain (ulevel: 0..128) ----

    fun readUlevel(caps: HapticsCapabilities = probe()): Int? {
        val path = caps.basePath ?: return null
        if (!caps.hasUlevel) return null
        return parseHexOrDecimal(SysfsUtils.readLine("$path/ulevel"))
            ?.coerceIn(ULEVEL_MIN, ULEVEL_MAX)
    }

    fun writeUlevel(value: Int, caps: HapticsCapabilities = probe()): Boolean {
        val path = caps.basePath ?: return false
        if (!caps.hasUlevel) return false
        val clamped = value.coerceIn(ULEVEL_MIN, ULEVEL_MAX)
        return SysfsUtils.writeLine("$path/ulevel", clamped.toString())
    }

    // ---- Waveform / Continuous Drive Gain (gain: 32..255, nominal 128 = 0x80) ----

    fun readGain(caps: HapticsCapabilities = probe()): Int? {
        val path = caps.basePath ?: return null
        if (!caps.hasGain) return null
        return parseHexOrDecimal(SysfsUtils.readLine("$path/gain"))
            ?.coerceIn(GAIN_MIN, GAIN_MAX)
    }

    fun writeGain(value: Int, caps: HapticsCapabilities = probe()): Boolean {
        val path = caps.basePath ?: return false
        if (!caps.hasGain) return false
        val clamped = value.coerceIn(GAIN_MIN, GAIN_MAX)
        return SysfsUtils.writeLine("$path/gain", clamped.toString())
    }

    // ---- AW8624 Battery Voltage Droop Compensation (ram_vbat_comp: 0 / 1) ----

    fun readVbatComp(caps: HapticsCapabilities = probe()): Boolean? {
        val path = caps.basePath ?: return null
        if (!caps.hasVbatComp) return null
        val line = SysfsUtils.readLine("$path/ram_vbat_comp") ?: return null
        val value = INT_REGEX.find(line)?.value?.toIntOrNull() ?: return null
        return value != 0
    }

    fun writeVbatComp(enabled: Boolean, caps: HapticsCapabilities = probe()): Boolean {
        val path = caps.basePath ?: return false
        if (!caps.hasVbatComp) return false
        return SysfsUtils.writeLine("$path/ram_vbat_comp", if (enabled) "1" else "0")
    }

    // ---- AW8624 Active Braking Cycles (cont_num_brk: 0..7) ----

    fun readBrakeCycles(caps: HapticsCapabilities = probe()): Int? {
        val path = caps.basePath ?: return null
        if (!caps.hasBrake) return null
        val line = SysfsUtils.readLine("$path/cont_num_brk") ?: return null
        return INT_REGEX.find(line)?.value?.toIntOrNull()?.coerceIn(BRAKE_MIN, BRAKE_MAX)
    }

    fun writeBrakeCycles(cycles: Int, caps: HapticsCapabilities = probe()): Boolean {
        val path = caps.basePath ?: return false
        if (!caps.hasBrake) return false
        val clamped = cycles.coerceIn(BRAKE_MIN, BRAKE_MAX)
        return SysfsUtils.writeLine("$path/cont_num_brk", clamped.toString())
    }

    // ---- AW8624 Continuous Drive & Overdrive Clamp (cont_drv: "lvl lvl_ov") ----

    fun readContDrv(caps: HapticsCapabilities = probe()): Pair<Int, Int>? {
        val path = caps.basePath ?: return null
        if (!caps.hasContDrv) return null
        val file = File("$path/cont_drv")
        if (!file.exists() || !file.canRead()) return null
        return try {
            val lines = file.readLines()
            var lvl: Int? = null
            var ov: Int? = null
            for (line in lines) {
                val lower = line.lowercase()
                val num = INT_REGEX.find(line)?.value?.toIntOrNull() ?: continue
                if (lower.contains("overdrive")) {
                    ov = num.coerceIn(CONT_DRV_MIN, CONT_DRV_MAX)
                } else if (lower.contains("level")) {
                    lvl = num.coerceIn(CONT_DRV_MIN, CONT_DRV_MAX)
                }
            }
            if (lvl != null && ov != null) Pair(lvl, ov) else null
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading cont_drv: ${e.message}")
            null
        }
    }

    fun writeContDrv(lvl: Int, ov: Int, caps: HapticsCapabilities = probe()): Boolean {
        val path = caps.basePath ?: return false
        if (!caps.hasContDrv) return false
        val safeLvl = lvl.coerceIn(CONT_DRV_MIN, CONT_DRV_MAX)
        val safeOv = ov.coerceIn(safeLvl, CONT_DRV_MAX)
        return SysfsUtils.writeLine("$path/cont_drv", "$safeLvl $safeOv")
    }

    // ---- Passive Non-Actuating Telemetry ----

    /**
     * Reads cached continuous F0 without actuating the LRA motor (`cont` simply reads registers).
     * Returns frequency in Hz (e.g. 205.0f) if a plausible F0 is cached.
     */
    fun readCachedF0Hz(caps: HapticsCapabilities = probe()): Float? {
        val path = caps.basePath ?: return null
        if (caps.chip != HapticsChip.AW8624) return null
        val line = SysfsUtils.readLine("$path/cont") ?: return null
        val raw = INT_REGEX.find(line)?.value?.toIntOrNull() ?: return null
        if (raw <= 0) return null
        // aw8624 reports f0 in 0.1 Hz units (e.g. 2050 == 205.0 Hz)
        val hz = raw / 10f
        return if (hz in 80f..350f) hz else null
    }

    fun readVbatMv(caps: HapticsCapabilities = probe()): Int? {
        val path = caps.basePath ?: return null
        if (!caps.hasVbatMonitor) return null
        val line = SysfsUtils.readLine("$path/vbat_monitor") ?: return null
        val mv = INT_REGEX.find(line)?.value?.toIntOrNull() ?: return null
        return if (mv in 2000..5500) mv else null
    }

    fun readRecoveryCount(caps: HapticsCapabilities = probe()): Int? {
        val path = caps.basePath ?: return null
        if (!caps.hasRecover) return null
        val line = SysfsUtils.readLine("$path/recover") ?: return null
        val parts = line.split(Regex("""\s+"""))
        return parts.lastOrNull()?.toIntOrNull()
    }

    // ---- On-Demand Actuating Calibration & Diagnostics (MUST run off UI thread) ----

    /**
     * Triggers hardware auto-calibration (`cali`).
     * On AW8624: runs F0 resonant frequency calibration and returns calibrated F0 in Hz.
     * On DRV2624: runs TI auto-calibration routine and returns null (status read from `cali_save`).
     */
    fun runAutoCalibration(caps: HapticsCapabilities = probe()): CalibrationResult {
        val path = caps.basePath ?: return CalibrationResult(false, null, null)
        if (!caps.hasCali) return CalibrationResult(false, null, null)

        val ok = SysfsUtils.writeLine("$path/cali", "1")
        if (!ok) {
            return CalibrationResult(false, null, null)
        }
        return when (caps.chip) {
            HapticsChip.AW8624 -> {
                val f0Line = SysfsUtils.readLine("$path/f0")
                val rawF0 = f0Line?.let { INT_REGEX.find(it)?.value?.toIntOrNull() }
                val f0Hz = rawF0?.takeIf { it in 800..3500 }?.let { it / 10f }
                val f0Trim = SysfsUtils.readLine("$path/f0_save")
                CalibrationResult(true, f0Hz, f0Trim)
            }
            HapticsChip.DRV2624 -> {
                val caliInfo = SysfsUtils.readLine("$path/cali_save")
                CalibrationResult(true, null, caliInfo)
            }
            HapticsChip.GENERIC_HAL_ONLY -> CalibrationResult(false, null, null)
        }
    }

    /**
     * Runs AW8624 oscillator trim calibration (only when `osc_rtp_24K_5s.bin` exists).
     */
    fun runOscillatorCalibration(caps: HapticsCapabilities = probe()): String? {
        val path = caps.basePath ?: return null
        if (!caps.hasOscCali) return null
        if (!SysfsUtils.writeLine("$path/osc_cali", "1")) return null
        return SysfsUtils.readLine("$path/osc_save") ?: SysfsUtils.readLine("$path/osc_cali")
    }

    /**
     * Measures live LRA coil resistance in milliohms (triggers a short measurement pulse).
     */
    fun measureLraResistanceMohm(caps: HapticsCapabilities = probe()): Int? {
        val path = caps.basePath ?: return null
        if (!caps.hasLraResistance) return null
        val line = SysfsUtils.readLine("$path/lra_resistance") ?: return null
        val mohm = INT_REGEX.find(line)?.value?.toIntOrNull() ?: return null
        return if (mohm in 500..100000) mohm else null
    }

    private fun parseHexOrDecimal(raw: String?): Int? {
        val token = raw?.let { HEX_OR_DEC_REGEX.find(it)?.value } ?: return null
        return try {
            if (token.startsWith("0x", ignoreCase = true)) {
                token.substring(2).toInt(16)
            } else {
                token.toInt(10)
            }
        } catch (_: NumberFormatException) {
            null
        }
    }
}

data class CalibrationResult(
    val success: Boolean,
    val measuredF0Hz: Float?,
    val detail: String?,
)
