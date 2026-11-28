/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.kcal

import android.os.Bundle
import android.util.Log
import com.android.settingslib.collapsingtoolbar.CollapsingToolbarBaseActivity
import com.android.settingslib.collapsingtoolbar.R as CollapsingToolbarR
import org.lineageos.settings.BootCompletedReceiver

class KcalSettingsActivity : CollapsingToolbarBaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!KcalUtils.isKcalSupported()) {
            Log.w(TAG, "KCAL is not supported on active kernel; disabling and closing activity")
            BootCompletedReceiver.setComponentEnabled(this, KcalSettingsActivity::class.java, false)
            BootCompletedReceiver.setComponentEnabled(this, KcalTileService::class.java, false)
            finish()
            return
        }

        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .replace(CollapsingToolbarR.id.content_frame, KcalSettingsFragment(), TAG)
                .commit()
        }
    }

    companion object {
        private const val TAG = "KcalSettingsActivity"
    }
}
