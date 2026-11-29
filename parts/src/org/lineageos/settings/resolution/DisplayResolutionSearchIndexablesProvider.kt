/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.resolution

import android.database.Cursor
import android.database.MatrixCursor
import android.provider.SearchIndexablesContract.INDEXABLES_XML_RES_COLUMNS
import android.provider.SearchIndexablesContract.NON_INDEXABLES_KEYS_COLUMNS
import android.provider.SearchIndexablesProvider
import org.lineageos.settings.R
import org.lineageos.settings.utils.SearchIndexableHelper

class DisplayResolutionSearchIndexablesProvider : SearchIndexablesProvider() {

    override fun onCreate(): Boolean = true

    override fun queryXmlResources(projection: Array<out String>?): Cursor =
        MatrixCursor(INDEXABLES_XML_RES_COLUMNS)

    override fun queryRawData(projection: Array<out String>?): Cursor {
        val ctx = context ?: return MatrixCursor(INDEXABLES_XML_RES_COLUMNS)
        return SearchIndexableHelper.buildSingleRawCursor(
            context = ctx,
            titleRes = R.string.display_resolution_title,
            summaryRes = R.string.display_resolution_summary_fallback,
            keywordsRes = R.string.display_resolution_keywords,
            iconRes = R.drawable.ic_display_resolution,
            action = "org.lineageos.settings.DISPLAY_RESOLUTION",
            targetActivityClass = DisplayResolutionSettingsActivity::class.java,
            key = "display_resolution_settings_entry",
        )
    }

    override fun queryNonIndexableKeys(projection: Array<out String>?): Cursor =
        MatrixCursor(NON_INDEXABLES_KEYS_COLUMNS)
}
