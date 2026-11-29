/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.resolution

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.lineageos.settings.R

class DisplayResolutionTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        DisplayResolutionManager.getInstance(this).toggleQuickPreset()
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val quick = VendorDisplayProbe.readQuickMetrics(this)

        tile.state = if (quick.isForcedSize) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.display_resolution_tile_label)
        tile.subtitle = "${VendorDisplayProbe.badgeForWidth(quick.baseWidth)} (${quick.baseWidth}×${quick.baseHeight})"
        tile.updateTile()
    }
}
