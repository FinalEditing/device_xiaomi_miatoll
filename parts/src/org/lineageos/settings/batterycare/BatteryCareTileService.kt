/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.batterycare

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.util.Locale
import org.lineageos.settings.R

/**
 * Quick Settings tile showing live battery health / charging power or fake-charge alert,
 * and opening the Battery Calibration & Diagnostics studio on tap.
 */
class BatteryCareTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, BatteryCareActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pi = PendingIntent.getActivity(
            this,
            201,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        startActivityAndCollapse(pi)
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val manager = BatteryCareManager.getInstance(this)
        val snap = BatteryCareNode.readSnapshot(this)

        tile.label = getString(R.string.battery_care_tile_label)
        val alert = manager.activeFakeChargeAlert
        when {
            alert?.isFakeOrFaulty == true -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = getString(R.string.battery_care_tile_fake_alert)
            }
            snap.isPlugged -> {
                tile.state = Tile.STATE_ACTIVE
                val w = snap.batteryPowerWatts ?: 0f
                val ma = snap.currentNowMa ?: 0
                tile.subtitle = getString(
                    R.string.battery_care_tile_charging_fmt,
                    String.format(Locale.US, "%.1f", w),
                    ma,
                )
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                val lastHealth = manager.loadLastHealthReport()
                tile.subtitle = when {
                    lastHealth != null -> getString(R.string.battery_care_tile_health_fmt, lastHealth.score)
                    snap.sohPct in 1..100 -> getString(R.string.battery_care_tile_health_fmt, snap.sohPct)
                    else -> getString(R.string.battery_care_tile_idle)
                }
            }
        }
        tile.updateTile()
    }
}
