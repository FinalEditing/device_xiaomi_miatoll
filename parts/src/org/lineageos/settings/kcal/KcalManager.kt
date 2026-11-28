/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.kcal

import android.content.Context
import android.content.SharedPreferences
import android.util.Log

/**
 * Immutable snapshot of KCAL display calibration settings.
 */
data class KcalConfig(
    val enabled: Boolean = true,
    val setOnBoot: Boolean = true,
    val minRgb: Int = KcalNode.RGB_MIN_DEFAULT,
    val red: Int = KcalNode.RGB_DEFAULT,
    val green: Int = KcalNode.RGB_DEFAULT,
    val blue: Int = KcalNode.RGB_DEFAULT,
    val saturation: Int = KcalNode.SAT_DEFAULT,
    val value: Int = KcalNode.VAL_DEFAULT,
    val contrast: Int = KcalNode.CONT_DEFAULT,
    val hue: Int = KcalNode.HUE_DEFAULT,
    val grayscale: Boolean = false,
    val invert: Boolean = false,
) {
    fun clamped(): KcalConfig {
        val safeMin = minRgb.coerceIn(KcalNode.RGB_MIN_HARD, KcalNode.RGB_MIN_UI_MAX)
        return copy(
            minRgb = safeMin,
            red = red.coerceIn(safeMin, KcalNode.RGB_MAX),
            green = green.coerceIn(safeMin, KcalNode.RGB_MAX),
            blue = blue.coerceIn(safeMin, KcalNode.RGB_MAX),
            saturation = saturation.coerceIn(KcalNode.SAT_MIN, KcalNode.SAT_MAX),
            value = value.coerceIn(KcalNode.VAL_MIN, KcalNode.VAL_MAX),
            contrast = contrast.coerceIn(KcalNode.CONT_MIN, KcalNode.CONT_MAX),
            hue = hue.coerceIn(KcalNode.HUE_MIN, KcalNode.HUE_MAX),
        )
    }
}

/**
 * Coordinates KCAL persistence (Device-Protected Storage for Direct Boot), live kernel sync,
 * input validation, and clean hardware HSIC register flushing on disable.
 */
class KcalManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences = appContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val capabilities: KcalCapabilities
        get() = KcalUtils.probeCapabilities()

    fun isSupported(): Boolean = KcalUtils.isKcalSupported()

    fun hasSavedUserConfig(): Boolean = prefs.getBoolean(KEY_CONFIGURED, false)

    fun loadConfig(): KcalConfig {
        if (!hasSavedUserConfig()) {
            return readFromKernel(fallback = KcalConfig())
        }
        return KcalConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            setOnBoot = prefs.getBoolean(KEY_SET_ON_BOOT, true),
            minRgb = prefs.getInt(KEY_MIN_RGB, KcalNode.RGB_MIN_DEFAULT),
            red = prefs.getInt(KEY_RED, KcalNode.RGB_DEFAULT),
            green = prefs.getInt(KEY_GREEN, KcalNode.RGB_DEFAULT),
            blue = prefs.getInt(KEY_BLUE, KcalNode.RGB_DEFAULT),
            saturation = prefs.getInt(KEY_SAT, KcalNode.SAT_DEFAULT),
            value = prefs.getInt(KEY_VAL, KcalNode.VAL_DEFAULT),
            contrast = prefs.getInt(KEY_CONT, KcalNode.CONT_DEFAULT),
            hue = prefs.getInt(KEY_HUE, KcalNode.HUE_DEFAULT),
            grayscale = prefs.getBoolean(KEY_GRAYSCALE, false),
            invert = prefs.getBoolean(KEY_INVERT, false),
        ).clamped()
    }

    /**
     * Reads live values from kernel sysfs so external tools (e.g. Franco Kernel Manager)
     * remain accurately reflected in Settings when KCAL is enabled.
     */
    fun syncFromKernel(): KcalConfig {
        val saved = loadConfig()
        val caps = capabilities
        if (!caps.isSupported) {
            return saved
        }

        val kernelEnabled = KcalUtils.readInt(KcalNode.ENABLE, if (saved.enabled) 1 else 0) == 1
        if (!kernelEnabled) {
            // Preserve the user's saved sliders while reflecting disabled kernel state.
            return saved.copy(enabled = false)
        }

        val synced = readFromKernel(fallback = saved).copy(
            enabled = true,
            setOnBoot = saved.setOnBoot,
        ).clamped()
        return synced
    }

    private fun readFromKernel(fallback: KcalConfig): KcalConfig {
        val caps = capabilities
        if (!caps.isSupported) {
            return fallback
        }
        val kernelEnabled = KcalUtils.readInt(KcalNode.ENABLE, if (fallback.enabled) 1 else 0) == 1
        val minRgb = if (caps.hasMin) {
            KcalUtils.readInt(KcalNode.MIN, fallback.minRgb)
        } else {
            fallback.minRgb
        }
        val rgb = if (caps.hasRgb) KcalUtils.readRgb() else null
        val kernelSat = if (caps.hasSat) {
            KcalUtils.readInt(KcalNode.SAT, fallback.saturation)
        } else {
            fallback.saturation
        }
        val isGrayscale = caps.hasSat && kernelSat == KcalNode.SAT_GRAYSCALE
        // Keep the user's last non-grayscale saturation when hardware is currently at 128.
        val resolvedSat = if (isGrayscale) {
            if (fallback.saturation > KcalNode.SAT_GRAYSCALE) fallback.saturation else KcalNode.SAT_DEFAULT
        } else {
            kernelSat
        }
        val value = if (caps.hasVal) KcalUtils.readInt(KcalNode.VAL, fallback.value) else fallback.value
        val contrast = if (caps.hasCont) KcalUtils.readInt(KcalNode.CONT, fallback.contrast) else fallback.contrast
        val hue = if (caps.hasHue) KcalUtils.readInt(KcalNode.HUE, fallback.hue) else fallback.hue
        val invert = if (caps.hasInvert) {
            KcalUtils.readInt(KcalNode.INVERT, if (fallback.invert) 1 else 0) == 1
        } else {
            false
        }

        return KcalConfig(
            enabled = kernelEnabled,
            setOnBoot = fallback.setOnBoot,
            minRgb = minRgb,
            red = rgb?.first ?: fallback.red,
            green = rgb?.second ?: fallback.green,
            blue = rgb?.third ?: fallback.blue,
            saturation = resolvedSat,
            value = value,
            contrast = contrast,
            hue = hue,
            grayscale = isGrayscale,
            invert = invert,
        ).clamped()
    }

    fun saveConfig(config: KcalConfig) {
        val safe = config.clamped()
        prefs.edit()
            .putBoolean(KEY_CONFIGURED, true)
            .putBoolean(KEY_ENABLED, safe.enabled)
            .putBoolean(KEY_SET_ON_BOOT, safe.setOnBoot)
            .putInt(KEY_MIN_RGB, safe.minRgb)
            .putInt(KEY_RED, safe.red)
            .putInt(KEY_GREEN, safe.green)
            .putInt(KEY_BLUE, safe.blue)
            .putInt(KEY_SAT, safe.saturation)
            .putInt(KEY_VAL, safe.value)
            .putInt(KEY_CONT, safe.contrast)
            .putInt(KEY_HUE, safe.hue)
            .putBoolean(KEY_GRAYSCALE, safe.grayscale)
            .putBoolean(KEY_INVERT, safe.invert)
            .apply()
    }

    /**
     * Persists and applies the full KCAL configuration to kernel sysfs.
     * When disabling KCAL, neutral values are flushed to hardware FIRST while kcal_enable=1
     * to avoid leaving stale PA HSIC registers stuck in the Qualcomm SDE pipeline.
     */
    fun applyAndSave(config: KcalConfig): KcalConfig {
        val safe = config.clamped()
        saveConfig(safe)
        applyToKernel(safe)
        return safe
    }

    fun applyToKernel(config: KcalConfig) {
        val caps = capabilities
        if (!caps.isSupported) {
            Log.d(TAG, "KCAL not supported by active kernel; skipping apply")
            return
        }

        val safe = config.clamped()
        if (!safe.enabled) {
            disableSafely(caps)
            return
        }

        // Write kcal_enable=1 first, then min floor before RGB so kernel clamping matches UI.
        KcalUtils.writeLine(KcalNode.ENABLE, "1")
        if (caps.hasMin) {
            KcalUtils.writeLine(KcalNode.MIN, safe.minRgb.toString())
        }
        if (caps.hasRgb) {
            KcalUtils.writeLine(KcalNode.KCAL, "${safe.red} ${safe.green} ${safe.blue}")
        }
        if (caps.hasSat) {
            val targetSat = if (safe.grayscale) KcalNode.SAT_GRAYSCALE else safe.saturation
            KcalUtils.writeLine(KcalNode.SAT, targetSat.toString())
        }
        if (caps.hasVal) {
            KcalUtils.writeLine(KcalNode.VAL, safe.value.toString())
        }
        if (caps.hasCont) {
            KcalUtils.writeLine(KcalNode.CONT, safe.contrast.toString())
        }
        if (caps.hasHue) {
            KcalUtils.writeLine(KcalNode.HUE, safe.hue.toString())
        }
        if (caps.hasInvert) {
            KcalUtils.writeLine(KcalNode.INVERT, if (safe.invert) "1" else "0")
        }
    }

    /**
     * Flushes neutral PCC & PA HSIC registers before setting kcal_enable=0 so hardware
     * saturation/contrast/value/hue do not stay latched after KCAL is disabled.
     */
    private fun disableSafely(caps: KcalCapabilities) {
        KcalUtils.writeLine(KcalNode.ENABLE, "1")
        if (caps.hasMin) {
            KcalUtils.writeLine(KcalNode.MIN, KcalNode.RGB_MIN_HARD.toString())
        }
        if (caps.hasRgb) {
            KcalUtils.writeLine(
                KcalNode.KCAL,
                "${KcalNode.RGB_DEFAULT} ${KcalNode.RGB_DEFAULT} ${KcalNode.RGB_DEFAULT}",
            )
        }
        if (caps.hasSat) {
            KcalUtils.writeLine(KcalNode.SAT, KcalNode.SAT_DEFAULT.toString())
        }
        if (caps.hasVal) {
            KcalUtils.writeLine(KcalNode.VAL, KcalNode.VAL_DEFAULT.toString())
        }
        if (caps.hasCont) {
            KcalUtils.writeLine(KcalNode.CONT, KcalNode.CONT_DEFAULT.toString())
        }
        if (caps.hasHue) {
            KcalUtils.writeLine(KcalNode.HUE, KcalNode.HUE_DEFAULT.toString())
        }
        if (caps.hasInvert) {
            KcalUtils.writeLine(KcalNode.INVERT, "0")
        }
        KcalUtils.writeLine(KcalNode.ENABLE, "0")
    }

    fun applyPreset(preset: KcalPreset): KcalConfig {
        val current = loadConfig()
        val updated = current.copy(
            enabled = true,
            red = preset.red,
            green = preset.green,
            blue = preset.blue,
            saturation = preset.saturation,
            value = preset.value,
            contrast = preset.contrast,
            hue = preset.hue,
            grayscale = false,
            invert = false,
        )
        return applyAndSave(updated)
    }

    fun resetToDefaults(): KcalConfig {
        val current = loadConfig()
        val defaults = KcalConfig(
            enabled = current.enabled,
            setOnBoot = current.setOnBoot,
        )
        return applyAndSave(defaults)
    }

    /**
     * Called on LOCKED_BOOT_COMPLETED and BOOT_COMPLETED.
     * Only writes to kernel if the user explicitly configured KCAL in XiaomiParts and
     * left "Apply on boot" enabled, avoiding conflicts with third-party kernel managers.
     */
    fun restoreOnBoot() {
        if (!isSupported()) {
            return
        }
        if (!hasSavedUserConfig()) {
            Log.i(TAG, "No saved XiaomiParts KCAL profile yet; leaving kernel defaults untouched")
            return
        }
        val config = loadConfig()
        if (!config.setOnBoot) {
            Log.i(TAG, "Apply on boot disabled by user; skipping KCAL restore")
            return
        }
        Log.i(TAG, "Restoring saved KCAL profile on boot (enabled=${config.enabled})")
        applyToKernel(config)
    }

    companion object {
        private const val TAG = "XiaomiParts.KcalManager"
        private const val PREFS_NAME = "kcal_prefs"

        private const val KEY_CONFIGURED = "kcal_user_configured"
        private const val KEY_ENABLED = "kcal_enabled"
        private const val KEY_SET_ON_BOOT = "kcal_set_on_boot"
        private const val KEY_MIN_RGB = "kcal_min_rgb"
        private const val KEY_RED = "kcal_red"
        private const val KEY_GREEN = "kcal_green"
        private const val KEY_BLUE = "kcal_blue"
        private const val KEY_SAT = "kcal_sat"
        private const val KEY_VAL = "kcal_val"
        private const val KEY_CONT = "kcal_cont"
        private const val KEY_HUE = "kcal_hue"
        private const val KEY_GRAYSCALE = "kcal_grayscale"
        private const val KEY_INVERT = "kcal_invert"

        @Volatile
        private var instance: KcalManager? = null

        fun getInstance(context: Context): KcalManager {
            return instance ?: synchronized(this) {
                instance ?: KcalManager(context).also { instance = it }
            }
        }
    }
}
