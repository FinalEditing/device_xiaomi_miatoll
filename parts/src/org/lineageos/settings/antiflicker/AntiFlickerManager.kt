/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.antiflicker

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.database.ContentObserver
import android.hardware.display.ColorDisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.Log
import kotlin.math.roundToInt
import org.lineageos.settings.display.DisplaySummaryProvider
import org.lineageos.settings.utils.SysfsUtils

enum class AntiFlickerMode(val value: Int, val prefValue: String) {
    REGULAR(0, "regular"),
    LOW_LIGHT(1, "low_light");

    companion object {
        fun fromInt(value: Int): AntiFlickerMode =
            if (value == 1) LOW_LIGHT else REGULAR

        fun fromPref(pref: String?): AntiFlickerMode =
            if (pref == LOW_LIGHT.prefValue) LOW_LIGHT else REGULAR
    }
}

enum class AntiFlickerBackend {
    HARDWARE_WLED_PCC,
    KERNEL_DC_NODE,
    SOFTWARE_EXTRA_DIM,
}

data class AntiFlickerTelemetry(
    val backend: AntiFlickerBackend,
    val panelName: String,
    val mode: AntiFlickerMode,
    val thresholdPct: Int,
    val hwThresholdLevel: Int,
    val requestedBlLevel: Int?,
    val hwBlLevel: Int?,
    val maxBlLevel: Int,
    val pccScalePct: Int,
    val cabcLockedOff: Boolean,
    val activeNow: Boolean,
)

/**
 * Coordinates miatoll's Anti-Flicker mode across calibrated kernel WLED5+PCC DC-dimming sysfs,
 * generic kernel DC nodes, or an automatic ColorDisplayManager low-light fallback on unpatched kernels.
 */
class AntiFlickerManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences = appContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var fallbackObserver: ContentObserver? = null

    fun detectBackend(): AntiFlickerBackend {
        if (SysfsUtils.isNodeWritable(AntiFlickerNode.MODE) &&
            SysfsUtils.isNodeWritable(AntiFlickerNode.THRESHOLD)
        ) {
            return AntiFlickerBackend.HARDWARE_WLED_PCC
        }
        if (SysfsUtils.firstWritableNode(AntiFlickerNode.DC_NODE_CANDIDATES) != null) {
            return AntiFlickerBackend.KERNEL_DC_NODE
        }
        return AntiFlickerBackend.SOFTWARE_EXTRA_DIM
    }

    fun getMode(): AntiFlickerMode {
        if (detectBackend() != AntiFlickerBackend.SOFTWARE_EXTRA_DIM &&
            !prefs.contains(KEY_MODE)
        ) {
            return syncModeFromKernel()
        }
        return AntiFlickerMode.fromPref(prefs.getString(KEY_MODE, AntiFlickerMode.REGULAR.prefValue))
    }

    fun getThresholdPct(): Int =
        prefs.getInt(KEY_THRESHOLD_PCT, AntiFlickerNode.THRESHOLD_PCT_DEFAULT)
            .coerceIn(AntiFlickerNode.THRESHOLD_PCT_MIN, AntiFlickerNode.THRESHOLD_PCT_MAX)

    fun setMode(mode: AntiFlickerMode): Boolean {
        prefs.edit()
            .putString(KEY_MODE, mode.prefValue)
            .apply()

        val applied = applyState(mode, getThresholdPct())
        notifyObservers()
        return applied
    }

    fun setThresholdPct(pct: Int): Boolean {
        val clamped = pct.coerceIn(AntiFlickerNode.THRESHOLD_PCT_MIN, AntiFlickerNode.THRESHOLD_PCT_MAX)
        prefs.edit()
            .putInt(KEY_THRESHOLD_PCT, clamped)
            .apply()

        val applied = applyState(getMode(), clamped)
        notifyObservers()
        return applied
    }

    fun toggleMode(): AntiFlickerMode {
        val next = if (getMode() == AntiFlickerMode.LOW_LIGHT) {
            AntiFlickerMode.REGULAR
        } else {
            AntiFlickerMode.LOW_LIGHT
        }
        setMode(next)
        return next
    }

    fun restoreOnBoot() {
        val savedMode = AntiFlickerMode.fromPref(
            prefs.getString(KEY_MODE, AntiFlickerMode.REGULAR.prefValue),
        )
        val savedPct = getThresholdPct()
        applyState(savedMode, savedPct)
    }

    private fun syncModeFromKernel(): AntiFlickerMode {
        val raw = when (detectBackend()) {
            AntiFlickerBackend.HARDWARE_WLED_PCC -> SysfsUtils.readInt(AntiFlickerNode.MODE, 0)
            AntiFlickerBackend.KERNEL_DC_NODE -> {
                val path = SysfsUtils.firstWritableNode(AntiFlickerNode.DC_NODE_CANDIDATES)
                if (path != null) SysfsUtils.readInt(path, 0) else 0
            }
            AntiFlickerBackend.SOFTWARE_EXTRA_DIM -> 0
        }
        return AntiFlickerMode.fromInt(raw)
    }

    private fun applyState(mode: AntiFlickerMode, thresholdPct: Int): Boolean {
        val backend = detectBackend()
        return when (backend) {
            AntiFlickerBackend.HARDWARE_WLED_PCC -> {
                unregisterFallbackObserver()
                val maxBl = probeMaxBacklight()
                val hwFloor = pctToWledLevel(thresholdPct, maxBl)
                val okThresh = SysfsUtils.writeLine(AntiFlickerNode.THRESHOLD, hwFloor.toString())
                val okMode = SysfsUtils.writeLine(AntiFlickerNode.MODE, mode.value.toString())
                Log.i(TAG, "Applied WLED5+PCC mode=${mode.name} threshold=$hwFloor ($thresholdPct%) ok=${okThresh && okMode}")
                okThresh && okMode
            }
            AntiFlickerBackend.KERNEL_DC_NODE -> {
                unregisterFallbackObserver()
                val path = SysfsUtils.firstWritableNode(AntiFlickerNode.DC_NODE_CANDIDATES)
                val ok = path != null && SysfsUtils.writeLine(path, mode.value.toString())
                Log.i(TAG, "Applied kernel DC node $path mode=${mode.name} ok=$ok")
                ok
            }
            AntiFlickerBackend.SOFTWARE_EXTRA_DIM -> {
                if (mode == AntiFlickerMode.LOW_LIGHT) {
                    registerFallbackObserver()
                } else {
                    unregisterFallbackObserver()
                }
                applySoftwareFallbackNow(mode, thresholdPct)
                true
            }
        }
    }

    private fun applySoftwareFallbackNow(mode: AntiFlickerMode, thresholdPct: Int) {
        val cdm = appContext.getSystemService(ColorDisplayManager::class.java) ?: return
        if (!ColorDisplayManager.isColorTransformAccelerated(appContext)) {
            return
        }
        if (mode != AntiFlickerMode.LOW_LIGHT) {
            if (cdm.isReduceBrightColorsActivated()) {
                cdm.setReduceBrightColorsActivated(false)
            }
            return
        }

        val currentPct = readSystemBrightnessPercent()
        val shouldActivate = currentPct <= thresholdPct
        if (shouldActivate) {
            val depthRatio = ((thresholdPct - currentPct).toFloat() / thresholdPct.coerceAtLeast(1))
                .coerceIn(0.15f, 1f)
            val strength = (AntiFlickerNode.FALLBACK_STRENGTH_MIN +
                depthRatio * (AntiFlickerNode.FALLBACK_STRENGTH_MAX - AntiFlickerNode.FALLBACK_STRENGTH_MIN))
                .roundToInt()
                .coerceIn(AntiFlickerNode.FALLBACK_STRENGTH_MIN, AntiFlickerNode.FALLBACK_STRENGTH_MAX)
            cdm.setReduceBrightColorsStrength(strength)
            if (!cdm.isReduceBrightColorsActivated()) {
                cdm.setReduceBrightColorsActivated(true)
            }
        } else if (cdm.isReduceBrightColorsActivated()) {
            cdm.setReduceBrightColorsActivated(false)
        }
    }

    private fun registerFallbackObserver() {
        if (fallbackObserver != null) {
            return
        }
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (detectBackend() == AntiFlickerBackend.SOFTWARE_EXTRA_DIM &&
                    getMode() == AntiFlickerMode.LOW_LIGHT
                ) {
                    applySoftwareFallbackNow(AntiFlickerMode.LOW_LIGHT, getThresholdPct())
                }
            }
        }
        appContext.contentResolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS),
            false,
            observer,
        )
        fallbackObserver = observer
    }

    private fun unregisterFallbackObserver() {
        val observer = fallbackObserver ?: return
        appContext.contentResolver.unregisterContentObserver(observer)
        fallbackObserver = null
    }

    fun getTelemetry(): AntiFlickerTelemetry {
        val backend = detectBackend()
        val mode = getMode()
        val thresholdPct = getThresholdPct()
        val panelName = probePanelName()

        if (backend == AntiFlickerBackend.HARDWARE_WLED_PCC) {
            val statusPairs = parseStatusMap(SysfsUtils.readLine(AntiFlickerNode.STATUS))
            val maxBl = statusPairs["max_bl"] ?: probeMaxBacklight()
            val hwFloor = statusPairs["threshold"] ?: pctToWledLevel(thresholdPct, maxBl)
            val reqBl = statusPairs["req_bl"]
            val hwBl = statusPairs["hw_bl"]
            val pccQ10 = statusPairs["pcc_q10"] ?: 1024
            val pccPct = ((pccQ10 * 100f) / 1024f).roundToInt().coerceIn(0, 100)
            val cabcOff = (statusPairs["cabc_off"] ?: if (mode == AntiFlickerMode.LOW_LIGHT) 1 else 0) == 1
            val activeNow = mode == AntiFlickerMode.LOW_LIGHT &&
                reqBl != null && reqBl in 1 until hwFloor
            return AntiFlickerTelemetry(
                backend = backend,
                panelName = panelName,
                mode = mode,
                thresholdPct = thresholdPct,
                hwThresholdLevel = hwFloor,
                requestedBlLevel = reqBl,
                hwBlLevel = hwBl,
                maxBlLevel = maxBl,
                pccScalePct = pccPct,
                cabcLockedOff = cabcOff,
                activeNow = activeNow,
            )
        }

        val maxBl = probeMaxBacklight()
        val curPct = readSystemBrightnessPercent()
        val activeNow = mode == AntiFlickerMode.LOW_LIGHT && curPct <= thresholdPct
        return AntiFlickerTelemetry(
            backend = backend,
            panelName = panelName,
            mode = mode,
            thresholdPct = thresholdPct,
            hwThresholdLevel = pctToWledLevel(thresholdPct, maxBl),
            requestedBlLevel = null,
            hwBlLevel = SysfsUtils.firstReadableNode(AntiFlickerNode.BACKLIGHT_CUR_CANDIDATES)
                ?.let { SysfsUtils.readInt(it, -1) }
                ?.takeIf { it >= 0 },
            maxBlLevel = maxBl,
            pccScalePct = 100,
            cabcLockedOff = backend == AntiFlickerBackend.KERNEL_DC_NODE && mode == AntiFlickerMode.LOW_LIGHT,
            activeNow = activeNow,
        )
    }

    private fun readSystemBrightnessPercent(): Int {
        val raw = Settings.System.getInt(
            appContext.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS,
            128,
        ).coerceIn(0, 255)
        return ((raw * 100f) / 255f).roundToInt().coerceIn(0, 100)
    }

    private fun probeMaxBacklight(): Int {
        val node = SysfsUtils.firstReadableNode(AntiFlickerNode.BACKLIGHT_MAX_CANDIDATES)
            ?: return AntiFlickerNode.BL_MAX_DEFAULT
        return SysfsUtils.readInt(node, AntiFlickerNode.BL_MAX_DEFAULT).coerceAtLeast(255)
    }

    private fun probePanelName(): String {
        val infoNode = SysfsUtils.firstReadableNode(AntiFlickerNode.PANEL_INFO_CANDIDATES)
        val raw = infoNode?.let { SysfsUtils.readLine(it) }?.lowercase() ?: ""
        return when {
            raw.contains("ft8756") || raw.contains("huaxing") -> "Huaxing FT8756 IPS LCD (PM6150L WLED5)"
            raw.contains("nt36675") || raw.contains("tianma") -> "Tianma NT36675 IPS LCD (PM6150L WLED5)"
            else -> "SM6250 IPS LCD (PM6150L WLED5)"
        }
    }

    private fun parseStatusMap(raw: String?): Map<String, Int> {
        if (raw.isNullOrBlank()) {
            return emptyMap()
        }
        val map = HashMap<String, Int>()
        for (token in raw.split(Regex("\\s+"))) {
            val eq = token.indexOf('=')
            if (eq > 0 && eq < token.length - 1) {
                val key = token.substring(0, eq)
                val value = token.substring(eq + 1).toIntOrNull()
                if (value != null) {
                    map[key] = value
                }
            }
        }
        return map
    }

    private fun pctToWledLevel(pct: Int, maxBl: Int): Int {
        val scaled = ((pct.coerceIn(1, 100) / 100f) * maxBl).roundToInt()
        return scaled.coerceIn(AntiFlickerNode.HW_THRESHOLD_MIN, AntiFlickerNode.HW_THRESHOLD_MAX)
    }

    private fun notifyObservers() {
        DisplaySummaryProvider.notifyAntiFlickerChanged(appContext)
        TileService.requestListeningState(
            appContext,
            ComponentName(appContext, AntiFlickerTileService::class.java),
        )
    }

    companion object {
        private const val TAG = "XiaomiParts.AntiFlicker"
        private const val PREFS_NAME = "anti_flicker_prefs"
        private const val KEY_MODE = "mode"
        private const val KEY_THRESHOLD_PCT = "threshold_pct"

        @Volatile
        private var instance: AntiFlickerManager? = null

        fun getInstance(context: Context): AntiFlickerManager {
            return instance ?: synchronized(this) {
                instance ?: AntiFlickerManager(context).also { instance = it }
            }
        }
    }
}
