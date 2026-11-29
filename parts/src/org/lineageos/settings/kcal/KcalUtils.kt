/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.kcal

import java.io.File
import org.lineageos.settings.utils.SysfsUtils

/**
 * Safe low-level sysfs I/O and dynamic kernel capability probing for KCAL.
 */
object KcalUtils {

    fun isNodeWritable(path: String): Boolean = SysfsUtils.isNodeWritable(path)

    /**
     * Returns true only if the running kernel exposes /sys/devices/platform/kcal_ctrl.0
     * with readable & writable core nodes (kcal and kcal_enable).
     */
    fun isKcalSupported(): Boolean {
        val dir = File(KcalNode.ROOT)
        if (!dir.exists() || !dir.isDirectory) {
            return false
        }
        return isNodeWritable(KcalNode.KCAL) && isNodeWritable(KcalNode.ENABLE)
    }

    fun probeCapabilities(): KcalCapabilities {
        val dir = File(KcalNode.ROOT)
        if (!dir.exists() || !dir.isDirectory) {
            return KcalCapabilities(
                hasRgb = false,
                hasEnable = false,
                hasMin = false,
                hasSat = false,
                hasVal = false,
                hasCont = false,
                hasHue = false,
                hasInvert = false,
            )
        }
        return KcalCapabilities(
            hasRgb = isNodeWritable(KcalNode.KCAL),
            hasEnable = isNodeWritable(KcalNode.ENABLE),
            hasMin = isNodeWritable(KcalNode.MIN),
            hasSat = isNodeWritable(KcalNode.SAT),
            hasVal = isNodeWritable(KcalNode.VAL),
            hasCont = isNodeWritable(KcalNode.CONT),
            hasHue = isNodeWritable(KcalNode.HUE),
            hasInvert = isNodeWritable(KcalNode.INVERT),
        )
    }

    fun readLine(path: String): String? = SysfsUtils.readLine(path)

    fun readInt(path: String, fallback: Int): Int = SysfsUtils.readInt(path, fallback)

    fun readRgb(): Triple<Int, Int, Int>? {
        val raw = readLine(KcalNode.KCAL) ?: return null
        val parts = raw.split(Regex("\\s+"))
        if (parts.size < 3) {
            return null
        }
        val r = parts[0].toIntOrNull() ?: return null
        val g = parts[1].toIntOrNull() ?: return null
        val b = parts[2].toIntOrNull() ?: return null
        return Triple(r, g, b)
    }

    fun writeLine(path: String, value: String): Boolean = SysfsUtils.writeLine(path, value)
}
