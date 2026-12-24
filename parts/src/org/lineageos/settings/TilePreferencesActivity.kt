/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import org.lineageos.settings.antiflicker.AntiFlickerSettingsActivity
import org.lineageos.settings.antiflicker.AntiFlickerTileService
import org.lineageos.settings.batterycare.BatteryCareActivity
import org.lineageos.settings.batterycare.BatteryCareTileService
import org.lineageos.settings.clearspeaker.ClearSpeakerActivity
import org.lineageos.settings.clearspeaker.ClearSpeakerTileService
import org.lineageos.settings.haptics.HapticsSettingsActivity
import org.lineageos.settings.haptics.HapticsTileService
import org.lineageos.settings.kcal.KcalSettingsActivity
import org.lineageos.settings.kcal.KcalUtils
import org.lineageos.settings.resolution.DisplayResolutionSettingsActivity
import org.lineageos.settings.resolution.DisplayResolutionTileService

/**
 * Dispatches SystemUI's long-press QS tile preferences intent to the matching XiaomiParts screen
 * based on [Intent.EXTRA_COMPONENT_NAME].
 */
class TilePreferencesActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val tileComponent = intent.getParcelableExtra(
            Intent.EXTRA_COMPONENT_NAME,
            ComponentName::class.java,
        )

        val targetClass = when (tileComponent?.className) {
            ClearSpeakerTileService::class.java.name -> ClearSpeakerActivity::class.java
            HapticsTileService::class.java.name -> HapticsSettingsActivity::class.java
            AntiFlickerTileService::class.java.name -> AntiFlickerSettingsActivity::class.java
            BatteryCareTileService::class.java.name -> BatteryCareActivity::class.java
            DisplayResolutionTileService::class.java.name -> DisplayResolutionSettingsActivity::class.java
            else -> if (KcalUtils.isKcalSupported()) {
                KcalSettingsActivity::class.java
            } else {
                AntiFlickerSettingsActivity::class.java
            }
        }

        startActivity(Intent(this, targetClass))
        finish()
    }
}
