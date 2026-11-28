/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.kcal

import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Safe low-level sysfs I/O and dynamic kernel capability probing for KCAL.
 */
object KcalUtils {
    private const val TAG = "XiaomiParts.KcalUtils"

    fun isNodeReadable(path: String): Boolean {
        val file = File(path)
        return file.exists() && file.isFile && file.canRead()
    }

    fun isNodeWritable(path: String): Boolean {
        val file = File(path)
        return file.exists() && file.isFile && file.canRead() && file.canWrite()
    }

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

    fun readLine(path: String): String? {
        val file = File(path)
        if (!file.exists() || !file.canRead()) {
            return null
        }
        return try {
            file.bufferedReader().use { it.readLine()?.trim() }
        } catch (e: IOException) {
            Log.w(TAG, "Failed to read $path: ${e.message}")
            null
        } catch (e: SecurityException) {
            Log.w(TAG, "Permission denied reading $path: ${e.message}")
            null
        }
    }

    fun readInt(path: String, fallback: Int): Int {
        val raw = readLine(path) ?: return fallback
        return raw.toIntOrNull() ?: fallback
    }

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

    fun writeLine(path: String, value: String): Boolean {
        val file = File(path)
        if (!file.exists() || !file.canWrite()) {
            return false
        }
        return try {
            file.writeText(value)
            true
        } catch (e: IOException) {
            Log.w(TAG, "Failed to write '$value' to $path: ${e.message}")
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "Permission denied writing to $path: ${e.message}")
            false
        }
    }
}
