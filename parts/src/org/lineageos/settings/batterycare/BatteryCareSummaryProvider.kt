/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.batterycare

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
 * Provides a live dynamic summary for the Battery Calibration & Diagnostics entry
 * injected into Settings -> Battery.
 */
class BatteryCareSummaryProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val keyHint = extras?.getString(META_DATA_PREFERENCE_KEYHINT)
        val matches = method == METHOD_BATTERY_CARE ||
            (method == METHOD_GET_DYNAMIC_SUMMARY && keyHint == KEY_BATTERY_CARE)
        if (!matches) return null

        val summary = buildSummary(ctx)
        return Bundle().apply {
            putString(META_DATA_PREFERENCE_SUMMARY, summary)
        }
    }

    private fun buildSummary(ctx: Context): String {
        val manager = BatteryCareManager.getInstance(ctx)

        // Priority 1: Active fake-charging warning
        if (manager.activeFakeChargeAlert?.isFakeOrFaulty == true) {
            return ctx.getString(R.string.battery_care_summary_fake_alert)
        }

        // Priority 2: Active guided calibration cycle
        val cal = manager.loadGuidedCalibration()
        if (cal.isActive) {
            return ctx.getString(
                R.string.battery_care_summary_calibrating_fmt,
                cal.stage.stepIndex.coerceIn(1, 3),
                3,
            )
        }

        // Priority 3: Last saved health audit report
        val health = manager.loadLastHealthReport()
        if (health != null) {
            val gradeLabel = gradeLabel(ctx, health.grade)
            return ctx.getString(R.string.battery_care_summary_health_fmt, gradeLabel, health.score)
        }

        // Priority 4: Quick live snapshot fallback
        val snap = manager.lastLiveSnapshot ?: BatteryCareNode.readSnapshot(ctx)
        return when {
            snap.hasSignificantSocDrift -> ctx.getString(R.string.battery_care_summary_drift_detected)
            snap.sohPct in 1..100 -> ctx.getString(R.string.battery_care_summary_soh_fmt, snap.sohPct)
            else -> ctx.getString(R.string.battery_care_summary_default)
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
        const val AUTHORITY = "org.lineageos.settings.batterycare.summary"
        private const val METHOD_BATTERY_CARE = "battery_care"
        private const val KEY_BATTERY_CARE = "battery_care_settings_entry"

        fun notifyChanged(context: Context) {
            val uri = Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(AUTHORITY)
                .appendPath(METHOD_BATTERY_CARE)
                .build()
            context.contentResolver.notifyChange(uri, null)
        }

        fun gradeLabel(context: Context, grade: HealthGrade): String = when (grade) {
            HealthGrade.EXCELLENT -> context.getString(R.string.battery_care_grade_excellent)
            HealthGrade.GOOD -> context.getString(R.string.battery_care_grade_good)
            HealthGrade.FAIR -> context.getString(R.string.battery_care_grade_fair)
            HealthGrade.DEGRADED -> context.getString(R.string.battery_care_grade_degraded)
        }
    }
}
