/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.kcal

import android.database.Cursor
import android.database.MatrixCursor
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_CLASS_NAME
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_ENTRIES
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_ICON_RESID
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_INTENT_ACTION
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_INTENT_TARGET_CLASS
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_INTENT_TARGET_PACKAGE
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_KEY
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_KEYWORDS
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_PAYLOAD
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_PAYLOAD_TYPE
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_RANK
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_SCREEN_TITLE
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_SUMMARY_OFF
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_SUMMARY_ON
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_TITLE
import android.provider.SearchIndexablesContract.COLUMN_INDEX_RAW_USER_ID
import android.provider.SearchIndexablesContract.INDEXABLES_RAW_COLUMNS
import android.provider.SearchIndexablesContract.INDEXABLES_XML_RES_COLUMNS
import android.provider.SearchIndexablesContract.NON_INDEXABLES_KEYS_COLUMNS
import android.provider.SearchIndexablesProvider
import org.lineageos.settings.R

/**
 * Exposes KCAL Display Color Calibration to Android Settings Search ONLY when the
 * active kernel actually supports KCAL.
 */
class KcalSearchIndexablesProvider : SearchIndexablesProvider() {

    override fun onCreate(): Boolean = true

    override fun queryXmlResources(projection: Array<out String>?): Cursor {
        return MatrixCursor(INDEXABLES_XML_RES_COLUMNS)
    }

    override fun queryRawData(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(INDEXABLES_RAW_COLUMNS)
        val ctx = context ?: return cursor
        if (!KcalUtils.isKcalSupported()) {
            return cursor
        }

        val row = arrayOfNulls<Any>(INDEXABLES_RAW_COLUMNS.size)
        row[COLUMN_INDEX_RAW_RANK] = 1
        row[COLUMN_INDEX_RAW_TITLE] = ctx.getString(R.string.kcal_title)
        row[COLUMN_INDEX_RAW_SUMMARY_ON] = ctx.getString(R.string.kcal_summary)
        row[COLUMN_INDEX_RAW_SUMMARY_OFF] = null
        row[COLUMN_INDEX_RAW_ENTRIES] = null
        row[COLUMN_INDEX_RAW_KEYWORDS] = ctx.getString(R.string.kcal_keywords)
        row[COLUMN_INDEX_RAW_SCREEN_TITLE] = ctx.getString(R.string.kcal_title)
        row[COLUMN_INDEX_RAW_CLASS_NAME] = null
        row[COLUMN_INDEX_RAW_ICON_RESID] = R.drawable.ic_kcal_palette
        row[COLUMN_INDEX_RAW_INTENT_ACTION] = "org.lineageos.settings.KCAL_SETTINGS"
        row[COLUMN_INDEX_RAW_INTENT_TARGET_PACKAGE] = ctx.packageName
        row[COLUMN_INDEX_RAW_INTENT_TARGET_CLASS] = KcalSettingsActivity::class.java.name
        row[COLUMN_INDEX_RAW_KEY] = "kcal_settings_entry"
        row[COLUMN_INDEX_RAW_USER_ID] = -1
        row[COLUMN_INDEX_RAW_PAYLOAD_TYPE] = null
        row[COLUMN_INDEX_RAW_PAYLOAD] = null
        cursor.addRow(row)
        return cursor
    }

    override fun queryNonIndexableKeys(projection: Array<out String>?): Cursor {
        return MatrixCursor(NON_INDEXABLES_KEYS_COLUMNS)
    }
}
