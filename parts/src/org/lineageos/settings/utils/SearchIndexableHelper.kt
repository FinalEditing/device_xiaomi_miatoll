/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.utils

import android.content.Context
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

/**
 * Builds single-entry Android Settings search cursor rows without boilerplate duplication.
 */
object SearchIndexableHelper {

    fun buildSingleRawCursor(
        context: Context,
        titleRes: Int,
        summaryRes: Int,
        keywordsRes: Int,
        iconRes: Int,
        action: String,
        targetActivityClass: Class<*>,
        key: String,
    ): MatrixCursor {
        val cursor = MatrixCursor(INDEXABLES_RAW_COLUMNS)
        val row = arrayOfNulls<Any>(INDEXABLES_RAW_COLUMNS.size)
        val title = context.getString(titleRes)
        row[COLUMN_INDEX_RAW_RANK] = 1
        row[COLUMN_INDEX_RAW_TITLE] = title
        row[COLUMN_INDEX_RAW_SUMMARY_ON] = context.getString(summaryRes)
        row[COLUMN_INDEX_RAW_SUMMARY_OFF] = null
        row[COLUMN_INDEX_RAW_ENTRIES] = null
        row[COLUMN_INDEX_RAW_KEYWORDS] = context.getString(keywordsRes)
        row[COLUMN_INDEX_RAW_SCREEN_TITLE] = title
        row[COLUMN_INDEX_RAW_CLASS_NAME] = null
        row[COLUMN_INDEX_RAW_ICON_RESID] = iconRes
        row[COLUMN_INDEX_RAW_INTENT_ACTION] = action
        row[COLUMN_INDEX_RAW_INTENT_TARGET_PACKAGE] = context.packageName
        row[COLUMN_INDEX_RAW_INTENT_TARGET_CLASS] = targetActivityClass.name
        row[COLUMN_INDEX_RAW_KEY] = key
        row[COLUMN_INDEX_RAW_USER_ID] = -1
        row[COLUMN_INDEX_RAW_PAYLOAD_TYPE] = null
        row[COLUMN_INDEX_RAW_PAYLOAD] = null
        cursor.addRow(row)
        return cursor
    }
}
