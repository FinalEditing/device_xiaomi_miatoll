/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.antiflicker

/**
 * Sysfs node constants and hardware calibration bounds for miatoll Anti-Flicker / DC Dimming.
 */
object AntiFlickerNode {
    const val ROOT = "/sys/devices/platform/anti_flicker"
    const val MODE = "$ROOT/mode"
    const val THRESHOLD = "$ROOT/threshold"
    const val STATUS = "$ROOT/status"

    /**
     * Candidate single-toggle kernel DC nodes (calibrated miatoll driver + standard Lineage/Xiaomi paths).
     */
    val DC_NODE_CANDIDATES = arrayOf(
        "$ROOT/dc",
        "/sys/devices/platform/soc/soc:qcom,dsi-display-primary/dc",
        "/sys/class/drm/card0-DSI-1/dc",
        "/sys/class/backlight/panel0-backlight/dc_dimming",
        "/sys/devices/platform/soc/ae00000.qcom,mdss_mdp/drm/card0/card0-DSI-1/dc",
    )

    val BACKLIGHT_MAX_CANDIDATES = arrayOf(
        "/sys/class/backlight/panel0-backlight/max_brightness",
        "/sys/class/backlight/wled:backlight/max_brightness",
    )

    val BACKLIGHT_CUR_CANDIDATES = arrayOf(
        "/sys/class/backlight/panel0-backlight/brightness",
        "/sys/class/backlight/wled:backlight/brightness",
    )

    val PANEL_INFO_CANDIDATES = arrayOf(
        "/sys/class/drm/card0-DSI-1/panel_info",
        "/sys/devices/platform/soc/soc:qcom,dsi-display-primary/panel_info",
    )

    // Calibrated PM6150L WLED5 constants (matches cust-pm6150l.dtsi & dsi-panel-*.dtsi bl_max_level=4095)
    const val BL_MAX_DEFAULT = 4095
    const val HW_THRESHOLD_MIN = 256
    const val HW_THRESHOLD_MAX = 2048

    // User-facing low-light threshold percentage bounds
    const val THRESHOLD_PCT_MIN = 10
    const val THRESHOLD_PCT_DEFAULT = 25
    const val THRESHOLD_PCT_MAX = 50

    // ReduceBrightColors fallback strength (~35%)
    const val FALLBACK_STRENGTH_MIN = 15
    const val FALLBACK_STRENGTH_DEFAULT = 38
    const val FALLBACK_STRENGTH_MAX = 70
}
