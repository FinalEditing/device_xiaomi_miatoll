/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.batterycare

import android.database.Cursor
import android.database.MatrixCursor
import android.provider.SearchIndexablesContract.INDEXABLES_RAW_COLUMNS
import android.provider.SearchIndexablesContract.INDEXABLES_XML_RES_COLUMNS
import android.provider.SearchIndexablesContract.NON_INDEXABLES_KEYS_COLUMNS
import android.provider.SearchIndexablesProvider
import org.lineageos.settings.R
import org.lineageos.settings.utils.SearchIndexableHelper

/**
 * Exposes Battery Calibration & Diagnostics to Android Settings Search in Arabic & English.
 */
class BatteryCareSearchIndexablesProvider : SearchIndexablesProvider() {

    override fun onCreate(): Boolean = true

    override fun queryXmlResources(projection: Array<out String>?): Cursor =
        MatrixCursor(INDEXABLES_XML_RES_COLUMNS)

    override fun queryRawData(projection: Array<out String>?): Cursor {
        val ctx = context ?: return MatrixCursor(INDEXABLES_RAW_COLUMNS)
        return SearchIndexableHelper.buildSingleRawCursor(
            context = ctx,
            titleRes = R.string.battery_care_title,
            summaryRes = R.string.battery_care_summary_default,
            keywordsRes = R.string.battery_care_keywords,
            iconRes = R.drawable.ic_battery_care,
            action = "org.lineageos.settings.BATTERY_CARE",
            targetActivityClass = BatteryCareActivity::class.java,
            key = "battery_care_entry",
        )
    }

    override fun queryNonIndexableKeys(projection: Array<out String>?): Cursor =
        MatrixCursor(NON_INDEXABLES_KEYS_COLUMNS)
}
