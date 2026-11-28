/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.kcal

/**
 * Curated color presets calibrated for miatoll IPS LCD panels.
 */
enum class KcalPreset(
    val key: String,
    val red: Int,
    val green: Int,
    val blue: Int,
    val saturation: Int,
    val value: Int,
    val contrast: Int,
    val hue: Int,
) {
    DEFAULT(
        key = "default",
        red = KcalNode.RGB_DEFAULT,
        green = KcalNode.RGB_DEFAULT,
        blue = KcalNode.RGB_DEFAULT,
        saturation = KcalNode.SAT_DEFAULT,
        value = KcalNode.VAL_DEFAULT,
        contrast = KcalNode.CONT_DEFAULT,
        hue = KcalNode.HUE_DEFAULT,
    ),
    VIVID(
        key = "vivid",
        red = 256,
        green = 256,
        blue = 256,
        saturation = 278,
        value = 253,
        contrast = 260,
        hue = 0,
    ),
    WARM(
        key = "warm",
        red = 256,
        green = 248,
        blue = 232,
        saturation = 258,
        value = 255,
        contrast = 255,
        hue = 0,
    ),
    COOL(
        key = "cool",
        red = 242,
        green = 248,
        blue = 256,
        saturation = 260,
        value = 255,
        contrast = 258,
        hue = 0,
    ),
    NIGHT_READING(
        key = "night_reading",
        red = 256,
        green = 230,
        blue = 190,
        saturation = 245,
        value = 245,
        contrast = 252,
        hue = 0,
    );

    companion object {
        const val KEY_CUSTOM = "custom"

        fun fromKey(key: String?): KcalPreset? = entries.firstOrNull { it.key == key }

        fun findMatchingKey(config: KcalConfig, caps: KcalCapabilities): String {
            if (config.grayscale || config.invert) {
                return KEY_CUSTOM
            }
            val match = entries.firstOrNull { preset ->
                val rgbOk = !caps.hasRgb ||
                    (config.red == preset.red && config.green == preset.green && config.blue == preset.blue)
                val satOk = !caps.hasSat || config.saturation == preset.saturation
                val valOk = !caps.hasVal || config.value == preset.value
                val contOk = !caps.hasCont || config.contrast == preset.contrast
                val hueOk = !caps.hasHue || config.hue == preset.hue
                rgbOk && satOk && valOk && contOk && hueOk
            }
            return match?.key ?: KEY_CUSTOM
        }
    }
}
