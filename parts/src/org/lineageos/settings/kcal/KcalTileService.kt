/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.kcal

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.lineageos.settings.R

/**
 * Quick Settings tile to quickly toggle the saved KCAL calibration profile ON/OFF.
 * Automatically disabled by BootCompletedReceiver on kernels without KCAL.
 */
class KcalTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val manager = KcalManager.getInstance(this)
        if (!manager.isSupported()) {
            updateTile()
            return
        }
        val current = manager.syncFromKernel()
        manager.applyAndSave(current.copy(enabled = !current.enabled))
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val manager = KcalManager.getInstance(this)
        if (!manager.isSupported()) {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.subtitle = getString(R.string.kcal_tile_subtitle_off)
            tile.updateTile()
            return
        }

        val current = manager.syncFromKernel()
        tile.label = getString(R.string.kcal_tile_label)
        if (current.enabled) {
            tile.state = Tile.STATE_ACTIVE
            tile.subtitle = getString(R.string.kcal_tile_subtitle_on)
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.subtitle = getString(R.string.kcal_tile_subtitle_off)
        }
        tile.updateTile()
    }
}
