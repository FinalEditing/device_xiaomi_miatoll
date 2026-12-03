/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.haptics

import android.database.Cursor
import android.database.MatrixCursor
import android.provider.SearchIndexablesContract.INDEXABLES_RAW_COLUMNS
import android.provider.SearchIndexablesContract.INDEXABLES_XML_RES_COLUMNS
import android.provider.SearchIndexablesContract.NON_INDEXABLES_KEYS_COLUMNS
import android.provider.SearchIndexablesProvider
import org.lineageos.settings.R
import org.lineageos.settings.utils.SearchIndexableHelper

/**
 * Exposes the Vibration & Haptics Control Studio to Android Settings Search.
 */
class HapticsSearchIndexablesProvider : SearchIndexablesProvider() {

    override fun onCreate(): Boolean = true

    override fun queryXmlResources(projection: Array<out String>?): Cursor =
        MatrixCursor(INDEXABLES_XML_RES_COLUMNS)

    override fun queryRawData(projection: Array<out String>?): Cursor {
        val ctx = context ?: return MatrixCursor(INDEXABLES_RAW_COLUMNS)
        return SearchIndexableHelper.buildSingleRawCursor(
            context = ctx,
            titleRes = R.string.haptics_title,
            summaryRes = R.string.haptics_summary,
            keywordsRes = R.string.haptics_keywords,
            iconRes = R.drawable.ic_haptics_studio,
            action = "org.lineageos.settings.HAPTICS_SETTINGS",
            targetActivityClass = HapticsSettingsActivity::class.java,
            key = "haptics_studio_entry",
        )
    }

    override fun queryNonIndexableKeys(projection: Array<out String>?): Cursor =
        MatrixCursor(NON_INDEXABLES_KEYS_COLUMNS)
}
