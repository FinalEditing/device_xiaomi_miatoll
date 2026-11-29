/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.display

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.android.settingslib.drawer.EntriesProvider.METHOD_GET_DYNAMIC_SUMMARY
import com.android.settingslib.drawer.TileUtils.META_DATA_PREFERENCE_KEYHINT
import com.android.settingslib.drawer.TileUtils.META_DATA_PREFERENCE_SUMMARY
import org.lineageos.settings.R
import org.lineageos.settings.antiflicker.AntiFlickerManager
import org.lineageos.settings.antiflicker.AntiFlickerMode
import org.lineageos.settings.resolution.VendorDisplayProbe

/**
 * Provides live dynamic summaries to Android's Display Settings screen for injected XiaomiParts items.
 */
class DisplaySummaryProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val keyHint = extras?.getString(META_DATA_PREFERENCE_KEYHINT)
        val summary = when {
            method == METHOD_ANTI_FLICKER ||
                (method == METHOD_GET_DYNAMIC_SUMMARY && keyHint == KEY_ANTI_FLICKER) -> {
                if (AntiFlickerManager.getInstance(ctx).getMode() == AntiFlickerMode.LOW_LIGHT) {
                    ctx.getString(R.string.anti_flicker_summary_low_light)
                } else {
                    ctx.getString(R.string.anti_flicker_mode_regular)
                }
            }
            method == METHOD_RESOLUTION ||
                (method == METHOD_GET_DYNAMIC_SUMMARY && keyHint == KEY_RESOLUTION) -> {
                val quick = VendorDisplayProbe.readQuickMetrics(ctx)
                val badge = VendorDisplayProbe.badgeForWidth(quick.baseWidth)
                "$badge (${quick.baseWidth} × ${quick.baseHeight})"
            }
            else -> return null
        }

        return Bundle().apply {
            putString(META_DATA_PREFERENCE_SUMMARY, summary)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val AUTHORITY = "org.lineageos.settings.display.summary"
        private const val METHOD_ANTI_FLICKER = "anti_flicker"
        private const val METHOD_RESOLUTION = "resolution"
        private const val KEY_ANTI_FLICKER = "anti_flicker_settings_entry"
        private const val KEY_RESOLUTION = "display_resolution_settings_entry"

        fun notifyAntiFlickerChanged(context: Context) {
            val uri = Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(AUTHORITY)
                .appendPath(METHOD_ANTI_FLICKER)
                .build()
            context.contentResolver.notifyChange(uri, null)
        }

        fun notifyResolutionChanged(context: Context) {
            val uri = Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(AUTHORITY)
                .appendPath(METHOD_RESOLUTION)
                .build()
            context.contentResolver.notifyChange(uri, null)
        }
    }
}
