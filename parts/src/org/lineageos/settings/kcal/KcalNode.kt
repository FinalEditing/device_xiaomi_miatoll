/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.kcal

/**
 * Sysfs node definitions, hardware ranges, and safe defaults for Qualcomm SDE/MDSS KCAL.
 */
object KcalNode {
    const val ROOT = "/sys/devices/platform/kcal_ctrl.0"

    const val KCAL = "$ROOT/kcal"
    const val ENABLE = "$ROOT/kcal_enable"
    const val MIN = "$ROOT/kcal_min"
    const val SAT = "$ROOT/kcal_sat"
    const val VAL = "$ROOT/kcal_val"
    const val CONT = "$ROOT/kcal_cont"
    const val HUE = "$ROOT/kcal_hue"
    const val INVERT = "$ROOT/kcal_invert"

    // Validated against kernel/xiaomi/sm6250/drivers/gpu/drm/msm/sde/sde_hw_kcal_ctrl.c
    const val RGB_MIN_HARD = 20
    const val RGB_MIN_UI_MAX = 200
    const val RGB_MIN_DEFAULT = 35
    const val RGB_MAX = 256
    const val RGB_DEFAULT = 256

    const val SAT_MIN = 128
    const val SAT_GRAYSCALE = 128
    const val SAT_MAX = 383
    const val SAT_DEFAULT = 255

    const val VAL_MIN = 128
    const val VAL_MAX = 383
    const val VAL_DEFAULT = 255

    const val CONT_MIN = 128
    const val CONT_MAX = 383
    const val CONT_DEFAULT = 255

    const val HUE_MIN = 0
    const val HUE_MAX = 1536
    const val HUE_DEFAULT = 0
}

/**
 * Runtime capability map probed individually per sysfs node so the ROM adapts
 * gracefully to any KCAL kernel variant (with or without optional nodes like kcal_invert).
 */
data class KcalCapabilities(
    val hasRgb: Boolean,
    val hasEnable: Boolean,
    val hasMin: Boolean,
    val hasSat: Boolean,
    val hasVal: Boolean,
    val hasCont: Boolean,
    val hasHue: Boolean,
    val hasInvert: Boolean,
) {
    val isSupported: Boolean
        get() = hasRgb && hasEnable

    val hasAnyPictureAdjustment: Boolean
        get() = hasSat || hasVal || hasCont || hasHue
}
