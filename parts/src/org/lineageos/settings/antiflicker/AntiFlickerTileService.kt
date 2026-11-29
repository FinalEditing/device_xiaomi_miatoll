/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.antiflicker

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.lineageos.settings.R

class AntiFlickerTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        AntiFlickerManager.getInstance(this).toggleMode()
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val mode = AntiFlickerManager.getInstance(this).getMode()
        val isLowLight = mode == AntiFlickerMode.LOW_LIGHT

        tile.state = if (isLowLight) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.anti_flicker_tile_label)
        tile.subtitle = getString(
            if (isLowLight) R.string.anti_flicker_mode_low_light else R.string.anti_flicker_mode_regular,
        )
        tile.updateTile()
    }
}
