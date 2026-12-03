/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.haptics

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.lineageos.settings.R

/**
 * Quick Settings tile that cycles vibration profiles:
 * Balanced -> Flagship Crisp -> Strong -> Gentle -> Muted.
 * Long-press opens the full Vibration & Haptics Control screen via TilePreferencesActivity.
 */
class HapticsTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        HapticsManager.getInstance(this).cycleQuickTileProfile()
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val manager = HapticsManager.getInstance(this)
        val config = manager.loadConfig()
        val caps = manager.capabilities

        tile.label = getString(R.string.haptics_tile_label)
        if (!config.masterEnabled) {
            tile.state = Tile.STATE_INACTIVE
            tile.subtitle = getString(R.string.haptics_tile_muted)
        } else {
            tile.state = Tile.STATE_ACTIVE
            val profileKey = HapticsProfile.detectKey(config, caps)
            val profileName = HapticsSummaryProvider.profileDisplayName(this, profileKey)
            tile.subtitle = if (caps.hasUlevel) {
                getString(R.string.haptics_tile_subtitle_fmt, profileName, config.motorMasterPercent)
            } else {
                profileName
            }
        }
        tile.updateTile()
    }
}
