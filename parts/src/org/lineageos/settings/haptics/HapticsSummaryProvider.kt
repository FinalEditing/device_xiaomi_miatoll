/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.haptics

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

/**
 * Provides a live dynamic summary for the Vibration & Haptics Control entry inside
 * Settings -> Sound & vibration.
 */
class HapticsSummaryProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val keyHint = extras?.getString(META_DATA_PREFERENCE_KEYHINT)
        val matches = method == METHOD_HAPTICS ||
            (method == METHOD_GET_DYNAMIC_SUMMARY && keyHint == KEY_HAPTICS)
        if (!matches) return null

        val manager = HapticsManager.getInstance(ctx)
        val config = manager.loadConfig()
        val caps = manager.capabilities
        val summary = if (!config.masterEnabled) {
            ctx.getString(R.string.haptics_summary_off)
        } else {
            val profileLabel = profileDisplayName(ctx, HapticsProfile.detectKey(config, caps))
            if (caps.hasUlevel) {
                ctx.getString(
                    R.string.haptics_summary_active_hw_fmt,
                    profileLabel,
                    config.motorMasterPercent,
                )
            } else {
                profileLabel
            }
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
        const val AUTHORITY = "org.lineageos.settings.haptics.summary"
        private const val METHOD_HAPTICS = "haptics"
        private const val KEY_HAPTICS = "haptics_studio_settings_entry"

        fun notifyChanged(context: Context) {
            val uri = Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(AUTHORITY)
                .appendPath(METHOD_HAPTICS)
                .build()
            context.contentResolver.notifyChange(uri, null)
        }

        fun profileDisplayName(context: Context, key: String): String = when (key) {
            HapticsProfile.BALANCED.key -> context.getString(R.string.haptics_profile_balanced)
            HapticsProfile.FLAGSHIP_CRISP.key -> context.getString(R.string.haptics_profile_crisp)
            HapticsProfile.STRONG_POCKET.key -> context.getString(R.string.haptics_profile_strong)
            HapticsProfile.GENTLE_DESK.key -> context.getString(R.string.haptics_profile_gentle)
            HapticsProfile.BATTERY_MINIMAL.key -> context.getString(R.string.haptics_profile_minimal)
            else -> context.getString(R.string.haptics_profile_custom)
        }
    }
}
