/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.utils

import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Shared low-level sysfs probing and I/O helpers with explicit security & error handling.
 */
object SysfsUtils {
    private const val TAG = "XiaomiParts.Sysfs"

    fun isNodeReadable(path: String): Boolean {
        val file = File(path)
        return file.exists() && file.isFile && file.canRead()
    }

    fun isNodeWritable(path: String): Boolean {
        val file = File(path)
        return file.exists() && file.isFile && file.canRead() && file.canWrite()
    }

    fun firstWritableNode(candidates: Array<String>): String? =
        candidates.firstOrNull { isNodeWritable(it) }

    fun firstReadableNode(candidates: Array<String>): String? =
        candidates.firstOrNull { isNodeReadable(it) }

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

    fun readInt(path: String, fallback: Int): Int =
        readLine(path)?.toIntOrNull() ?: fallback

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
