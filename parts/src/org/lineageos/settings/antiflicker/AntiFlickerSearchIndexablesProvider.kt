/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.antiflicker

import android.database.Cursor
import android.database.MatrixCursor
import android.provider.SearchIndexablesContract.INDEXABLES_XML_RES_COLUMNS
import android.provider.SearchIndexablesContract.NON_INDEXABLES_KEYS_COLUMNS
import android.provider.SearchIndexablesProvider
import org.lineageos.settings.R
import org.lineageos.settings.utils.SearchIndexableHelper

class AntiFlickerSearchIndexablesProvider : SearchIndexablesProvider() {

    override fun onCreate(): Boolean = true

    override fun queryXmlResources(projection: Array<out String>?): Cursor =
        MatrixCursor(INDEXABLES_XML_RES_COLUMNS)

    override fun queryRawData(projection: Array<out String>?): Cursor {
        val ctx = context ?: return MatrixCursor(INDEXABLES_XML_RES_COLUMNS)
        return SearchIndexableHelper.buildSingleRawCursor(
            context = ctx,
            titleRes = R.string.anti_flicker_title,
            summaryRes = R.string.anti_flicker_mode_low_light_summary,
            keywordsRes = R.string.anti_flicker_keywords,
            iconRes = R.drawable.ic_anti_flicker,
            action = "org.lineageos.settings.ANTI_FLICKER",
            targetActivityClass = AntiFlickerSettingsActivity::class.java,
            key = "anti_flicker_settings_entry",
        )
    }

    override fun queryNonIndexableKeys(projection: Array<out String>?): Cursor =
        MatrixCursor(NON_INDEXABLES_KEYS_COLUMNS)
}
